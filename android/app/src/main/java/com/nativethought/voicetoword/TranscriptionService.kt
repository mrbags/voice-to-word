// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Does the actual work of a session: records (or decodes a file), splits the
 * audio at pauses, transcribes it with Whisper and keeps the Word document up
 * to date.
 *
 * It is a "foreground service": Android keeps it running, with a
 * notification, while you use other apps. That matters because in "Phone
 * audio" mode you switch to the app that's reading aloud.
 *
 * Two threads do the work, like the desktop app's live mode:
 *
 *   recorder thread:  audio source -> Segmenter -> queue of utterances
 *   worker thread:    queue -> Whisper -> Word document + screen
 *
 * so recording never pauses while Whisper is busy. For files the queue is
 * kept short, so a long file isn't decoded into memory all at once.
 */
class TranscriptionService : Service() {

    companion object {
        private const val TAG = "VoiceToWord"
        private const val ACTION_START = "com.nativethought.voicetoword.START"
        private const val ACTION_STOP = "com.nativethought.voicetoword.STOP"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_FILE = "file"
        private const val EXTRA_FILE_NAME = "fileName"
        private const val EXTRA_MODEL = "model"
        private const val EXTRA_WORDS = "words"
        private const val EXTRA_TIMESTAMPS = "timestamps"
        private const val EXTRA_PROJECTION_CODE = "projectionCode"
        private const val EXTRA_PROJECTION_DATA = "projectionData"
        private const val CHANNEL = "session"
        private const val NOTIFICATION_ID = 1

        /** Folder in the phone's Documents where transcripts are saved. */
        const val FOLDER = "Voice-to-Word"

        /** Start a session. For [Source.PHONE], pass the screen-capture consent result. */
        fun start(
            context: Context, source: Source, model: WhisperModel, words: String, timestamps: Boolean,
            file: Uri? = null, fileName: String? = null,
            projectionCode: Int = 0, projectionData: Intent? = null,
        ) {
            val intent = Intent(context, TranscriptionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SOURCE, source.name)
                putExtra(EXTRA_MODEL, model.id)
                putExtra(EXTRA_WORDS, words)
                putExtra(EXTRA_TIMESTAMPS, timestamps)
                putExtra(EXTRA_FILE_NAME, fileName)
                putExtra(EXTRA_PROJECTION_CODE, projectionCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
                if (file != null) {
                    // Pass on our permission to read the chosen file.
                    data = file
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            context.startForegroundService(intent)
        }

        /** Ask the running session to stop (it finishes the last words first). */
        fun stop(context: Context) {
            context.startService(Intent(context, TranscriptionService::class.java).setAction(ACTION_STOP))
        }
    }

    @Volatile private var stopRequested = false
    private var worker: Thread? = null
    private var projection: MediaProjection? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> requestStop()
            ACTION_START -> if (worker?.isAlive != true) begin(intent)
        }
        return START_NOT_STICKY
    }

    private fun requestStop() {
        if (worker?.isAlive != true) { stopSelf(); return }
        stopRequested = true
        Session.update { it.copy(phase = Phase.STOPPING, status = "Stopping — finishing the last few words…") }
    }

    // ------------------------------------------------------------------ start

    private fun begin(intent: Intent) {
        val source = Source.valueOf(intent.getStringExtra(EXTRA_SOURCE)!!)
        val model = WhisperModel.fromId(intent.getStringExtra(EXTRA_MODEL))
        val words = intent.getStringExtra(EXTRA_WORDS).orEmpty()
        val timestamps = intent.getBooleanExtra(EXTRA_TIMESTAMPS, false)
        val file = intent.data
        val fileName = intent.getStringExtra(EXTRA_FILE_NAME)

        // Android requires the notification to appear right away, with the
        // kind of work declared (screen-capture audio, microphone, or files).
        val type = when (source) {
            Source.PHONE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            Source.MIC -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            Source.FILE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(source), type)
        } catch (e: Exception) {
            fail("Android didn't allow recording to start: ${e.message}")
            stopSelf(); return
        }

        // Phone audio: turn the consent into a MediaProjection (only allowed
        // once the foreground service is running).
        if (source == Source.PHONE) {
            val code = intent.getIntExtra(EXTRA_PROJECTION_CODE, 0)
            val data = IntentCompat.getParcelableExtra(intent, EXTRA_PROJECTION_DATA, Intent::class.java)
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projection = data?.let { runCatching { mpm.getMediaProjection(code, it) }.getOrNull() }
            if (projection == null) {
                fail("Couldn't start recording the phone's audio. Please try again.")
                finishService(); return
            }
            // If you tap "Stop sharing" in Android's own controls, stop too.
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { requestStop() }
            }, Handler(mainLooper))
        }

        stopRequested = false
        Session.update {
            SessionState(phase = Phase.PREPARING, source = source, status = "Getting ready…")
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceToWord:session")
            .apply { acquire(6 * 60 * 60 * 1000L) }   // safety limit: 6 hours

        worker = thread(name = "transcriber") {
            runSession(source, model, words, timestamps, file, fileName)
        }
    }

    // ---------------------------------------------------------------- session

    private fun runSession(
        source: Source, model: WhisperModel, words: String, timestamps: Boolean,
        file: Uri?, fileName: String?,
    ) {
        var engine: WhisperEngine? = null
        var live: LiveSource? = null
        try {
            // 1. The speech model: download once, then load.
            if (!ModelStore.isDownloaded(this, model)) {
                ModelStore.ensure(this, model, onProgress = { p ->
                    Session.update {
                        it.copy(status = "Downloading the ${model.label} speech model (${model.sizeLabel}, only once)… ${(p * 100).toInt()}%",
                            progress = p)
                    }
                }, cancelled = { stopRequested })
            }
            if (stopRequested) { done("Stopped."); return }
            Session.update { it.copy(status = "Loading the speech model…", progress = null) }
            engine = WhisperEngine.load(ModelStore.file(this, model).path, model.englishOnly)
            Log.i(TAG, "whisper: ${WhisperEngine.systemInfo()}")

            // 2. The Word document.
            val now = Date()
            val title = if (source == Source.FILE) "Transcript: ${fileName ?: "audio file"}" else "Transcript"
            val subtitle = "Transcribed " + SimpleDateFormat("MMMM d, yyyy 'at' h:mm a", Locale.US).format(now)
            val name = if (source == Source.FILE && fileName != null)
                "${fileName.substringBeforeLast('.')} - transcript.docx"
            else "Transcript_" + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(now) + ".docx"
            val writer = DocxWriter(title, subtitle, timestamps)
            val doc = TranscriptFile.create(this, name)
            doc.write(writer)
            Session.update { it.copy(documentUri = doc.uri, documentLabel = doc.label) }

            // 3. Start recording / decoding on its own thread.
            val queue: BlockingQueue<Any> =
                if (source == Source.FILE) ArrayBlockingQueue(3) else LinkedBlockingQueue()
            val end = Any()            // marks the end of the audio
            var recorderError: String? = null

            val recorder = when (source) {
                Source.PHONE, Source.MIC -> {
                    live = if (source == Source.PHONE) PhoneAudioSource(projection!!) else MicrophoneSource()
                    val src = live
                    thread(name = "recorder") {
                        val seg = Segmenter(src.rate) { queue.put(it) }
                        val buf = FloatArray(src.rate / 20)   // 50 ms
                        try {
                            while (!stopRequested) {
                                val n = src.read(buf)
                                if (n < 0) { recorderError = "Recording stopped unexpectedly (error $n)."; break }
                                if (n == 0) seg.feedSilence(0.05) else seg.feed(buf, n)
                            }
                            seg.flush()
                        } finally {
                            queue.put(end)
                        }
                    }
                }
                Source.FILE -> thread(name = "decoder") {
                    var seg: Segmenter? = null
                    try {
                        AudioFileDecoder.decode(this, file!!,
                            onFormat = { rate -> seg = Segmenter(rate) { queue.put(it) } },
                            onSamples = { seg!!.feed(it) },
                            onProgress = { p ->
                                Session.update { it.copy(progress = p, status = if (it.phase == Phase.STOPPING) it.status
                                    else "Transcribing… ${(p * 100).toInt()}%") }
                            },
                            cancelled = { stopRequested })
                        seg?.flush()
                    } catch (e: Exception) {
                        recorderError = e.message
                    } finally {
                        queue.put(end)
                    }
                }
            }

            Session.update {
                it.copy(phase = Phase.RUNNING, progress = if (source == Source.FILE) 0f else null,
                    status = listeningStatus(source, 0))
            }

            // 4. Transcribe utterances as they arrive.
            var saveProblem = false
            val pipeline = TranscriptionPipeline({ audio, prompt -> engine.transcribe(audio, prompt) }, words) {
                text, newParagraph, start ->
                writer.add(text, newParagraph, formatClock(start))
                saveProblem = !doc.write(writer)
                Session.update { it.copy(transcript = writer.plainText) }
            }
            while (true) {
                val item = queue.take()
                if (item === end) break
                pipeline.process(item as Utterance)
                Session.update {
                    if (it.phase != Phase.RUNNING) it
                    else it.copy(status = if (saveProblem) "⚠ Couldn't save the document. Is storage full?"
                                          else if (source == Source.FILE) it.status
                                          else listeningStatus(source, queue.size))
                }
            }
            recorder.join()

            // 5. Finished.
            if (!doc.write(writer)) throw IllegalStateException("Couldn't save the document. Is storage full?")
            if (recorderError != null) fail(recorderError!!) else done("Done. Saved to ${doc.label}")
        } catch (e: Exception) {
            Log.e(TAG, "session failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        } finally {
            live?.stop()
            engine?.close()
            mainExecutor.execute { finishService() }
        }
    }

    private fun listeningStatus(source: Source, backlog: Int): String {
        val base = when (source) {
            Source.PHONE -> "Listening to the phone's audio… Switch to the app that's speaking."
            Source.MIC -> "Listening to the microphone…"
            Source.FILE -> "Transcribing…"
        }
        return if (backlog > 0) "$base ($backlog waiting)" else base
    }

    private fun done(message: String) =
        Session.update { it.copy(phase = Phase.DONE, status = message, progress = null) }

    private fun fail(message: String) =
        Session.update { it.copy(phase = Phase.ERROR, status = message, progress = null) }

    private fun finishService() {
        projection?.stop()
        projection = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRequested = true
        super.onDestroy()
    }

    // ----------------------------------------------------------- notification

    private fun notification(source: Source): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Transcribing", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Shown while Voice-to-Word is listening or transcribing" })
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, TranscriptionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val text = when (source) {
            Source.PHONE -> "Transcribing the phone's audio"
            Source.MIC -> "Transcribing the microphone"
            Source.FILE -> "Transcribing an audio file"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Voice-to-Word")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}

/**
 * The transcript's .docx file in the phone's Documents/Voice-to-Word folder,
 * where Word, Google Docs and file managers can find it. Saved through
 * Android's MediaStore, which needs no storage permission.
 */
class TranscriptFile private constructor(
    private val context: Context,
    val uri: Uri,
    /** Where it is, in words, for the screen. */
    val label: String,
) {
    /** Rewrite the whole document. Returns false if it couldn't be saved. */
    fun write(writer: DocxWriter): Boolean = try {
        // "wt" = write and truncate, so a shorter file never keeps old bytes.
        context.contentResolver.openOutputStream(uri, "wt")!!.use { writer.save(it) }
        true
    } catch (e: Exception) {
        Log.w("VoiceToWord", "save failed", e)
        false
    }

    companion object {
        const val MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

        fun create(context: Context, displayName: String): TranscriptFile {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, MIME)
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOCUMENTS}/${TranscriptionService.FOLDER}")
            }
            val uri = context.contentResolver.insert(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("Couldn't create the document in Documents/${TranscriptionService.FOLDER}.")
            // Android may have renamed it (e.g. "name (1).docx") if the name was taken.
            val actual = context.contentResolver.query(uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: displayName
            return TranscriptFile(context, uri, "Documents/${TranscriptionService.FOLDER}/$actual")
        }
    }
}

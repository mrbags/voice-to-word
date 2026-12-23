// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import java.io.IOException
import java.nio.ByteOrder

/**
 * A live audio source: the phone's own audio, or a microphone.
 *
 * [read] blocks until audio arrives and fills the buffer with mono samples
 * between -1 and 1, returning how many it wrote (or a negative number if the
 * recording has failed).
 */
interface LiveSource {
    val rate: Int
    fun read(buffer: FloatArray): Int
    fun stop()
}

/**
 * Records a live source with Android's AudioRecord, as 16-bit mono.
 * Shared by [PhoneAudioSource] and [MicrophoneSource].
 */
abstract class AudioRecordSource : LiveSource {
    protected abstract val record: AudioRecord
    private var shorts = ShortArray(0)

    protected fun begin() {
        check(record.state == AudioRecord.STATE_INITIALIZED) { "Couldn't open the audio recorder." }
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            "Recording didn't start. Another app may be using the microphone."
        }
    }

    override fun read(buffer: FloatArray): Int {
        if (shorts.size != buffer.size) shorts = ShortArray(buffer.size)
        val n = record.read(shorts, 0, shorts.size)
        for (i in 0 until maxOf(n, 0)) buffer[i] = shorts[i] / 32768f
        return n
    }

    override fun stop() {
        runCatching { record.stop() }
        record.release()
    }

    companion object {
        /** About 100 ms of buffering, and never less than Android's minimum. */
        fun bufferBytes(rate: Int): Int =
            maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT), rate / 5 * 2)

        fun monoFormat(rate: Int): AudioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
    }
}

/**
 * "Phone audio": records what other apps on the phone are playing, the
 * Android counterpart of "This computer's audio" on Windows and macOS.
 *
 * Uses AudioPlaybackCapture (Android 10+). Android only allows it after the
 * user agrees to the screen-capture prompt, which is where [projection] comes
 * from; only the sound is used.
 *
 * Android lets apps capture media, game and "unknown" sounds. Apps can opt
 * out of being recorded (some streaming and calling apps do), and phone
 * calls and alarms are never included.
 */
class PhoneAudioSource @SuppressLint("MissingPermission") constructor(projection: MediaProjection) :
    AudioRecordSource() {

    // Ask Android for 16 kHz directly: it converts for us, and that is
    // exactly what Whisper needs.
    override val rate = WHISPER_RATE

    override val record: AudioRecord = AudioRecord.Builder()
        .setAudioFormat(monoFormat(rate))
        .setBufferSizeInBytes(bufferBytes(rate))
        .setAudioPlaybackCaptureConfig(
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build())
        .build()

    init { begin() }
}

/** "Microphone": for a voice playing on another device in the room. */
class MicrophoneSource @SuppressLint("MissingPermission") constructor() : AudioRecordSource() {
    override val rate = WHISPER_RATE

    // VOICE_RECOGNITION is the input Android tunes for speech recognition:
    // no automatic volume changes that would confuse the pause detection.
    override val record: AudioRecord = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        .setAudioFormat(monoFormat(rate))
        .setBufferSizeInBytes(bufferBytes(rate))
        .build()

    init { begin() }
}

/**
 * "Audio file": decodes an audio or video file (mp3, m4a, wav, mp4, ...) to
 * mono samples with Android's built-in decoders.
 */
object AudioFileDecoder {

    /**
     * Decode [uri], passing mono samples to [onSamples] at the file's own
     * sample rate (the Segmenter converts it).
     *
     * @param onFormat called once with the sample rate, before any samples
     * @param onProgress called with 0..1 as decoding proceeds
     * @param cancelled checked regularly; return true to stop early
     * @throws IOException if the file has no audio or can't be decoded
     */
    fun decode(
        context: Context,
        uri: Uri,
        onFormat: (rate: Int) -> Unit,
        onSamples: (FloatArray) -> Unit,
        onProgress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            // Find the first audio track.
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("This file has no audio track.")
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION))
                inFormat.getLong(MediaFormat.KEY_DURATION) else 0L

            val mime = inFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inFormat, null, null, 0)
            codec.start()

            var rate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floatPcm = false
            var announced = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false

            while (!cancelled()) {
                // Feed compressed data to the decoder.
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                // Collect decoded PCM audio.
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIndex >= 0 -> {
                        if (!announced) { onFormat(rate); announced = true }
                        val out = codec.getOutputBuffer(outIndex)!!.order(ByteOrder.nativeOrder())
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        val mono = toMono(out, channels, floatPcm)
                        codec.releaseOutputBuffer(outIndex, false)
                        if (mono.isNotEmpty()) onSamples(mono)
                        if (durationUs > 0) onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            onProgress(1f)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Couldn't read this file: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    /** Average the channels of decoded PCM (16-bit or float) into mono floats. */
    private fun toMono(buf: java.nio.ByteBuffer, channels: Int, floatPcm: Boolean): FloatArray {
        val ch = maxOf(1, channels)
        return if (floatPcm) {
            val fb = buf.asFloatBuffer()
            val frames = fb.remaining() / ch
            FloatArray(frames) { i -> var s = 0f; for (c in 0 until ch) s += fb.get(i * ch + c); s / ch }
        } else {
            val sb = buf.asShortBuffer()
            val frames = sb.remaining() / ch
            FloatArray(frames) { i -> var s = 0f; for (c in 0 until ch) s += sb.get(i * ch + c); s / ch / 32768f }
        }
    }
}

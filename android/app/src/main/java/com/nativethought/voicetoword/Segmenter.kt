// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Whisper models are trained on 16 kHz mono audio. */
const val WHISPER_RATE = 16_000

/** A silence longer than this many seconds starts a new paragraph. */
const val PARAGRAPH_GAP_S = 2.0

/** One finished piece of speech, ready for Whisper. */
class Utterance(
    /** 16 kHz mono audio, -1..1. */
    val audio: FloatArray,
    /** True if a long pause came before it, so it starts a new paragraph. */
    val newParagraph: Boolean,
    /** When it started, in seconds since recording began (for timestamps). */
    val startSeconds: Double,
)

/**
 * Cuts a continuous audio stream into utterances at the pauses between
 * sentences. This is a direct port of the Segmenter in the desktop app
 * (voice_to_word.py), with the same settings, so both behave the same.
 *
 * How it decides what is speech: audio is examined in 30 ms "frames". For
 * each frame we measure its loudness (RMS). While nobody is speaking we keep
 * a running average of the background noise; a frame counts as speech when
 * it is clearly louder than that (3x the noise, with a fixed minimum).
 *
 * How it decides where to cut:
 *  * a pause of END_SILENCE_S ends the utterance;
 *  * very long stretches without a clear pause are cut at any short pause
 *    once they pass SOFT_MAX_S, and always before HARD_MAX_S, because
 *    Whisper only looks at 30 seconds at a time.
 *
 * Time is measured on an "audio clock" (seconds of audio received), not the
 * wall clock, so paragraph breaks and timestamps stay right even when the
 * phone is busy, and so audio files work exactly like live audio.
 *
 * @param rate sample rate of the incoming audio (e.g. 48000)
 * @param onUtterance called with each finished utterance
 */
class Segmenter(private val rate: Int, private val onUtterance: (Utterance) -> Unit) {

    companion object {
        const val FRAME_S = 0.03          // length of one analysis frame
        const val END_SILENCE_S = 0.7     // a pause this long ends an utterance
        const val SOFT_MAX_S = 15.0       // past this length, cut at any short pause...
        const val SOFT_SILENCE_S = 0.25   // ...this long
        const val HARD_MAX_S = 28.0       // never let an utterance grow beyond this
        const val MIN_SPEECH_S = 0.3      // ignore blips shorter than this
        const val PREROLL_FRAMES = 10     // keep 0.3 s from before speech starts
        const val MIN_THRESHOLD = 0.006f  // quietest sound that can count as speech
    }

    private val frameLen = max(1, (rate * FRAME_S).toInt())

    // Samples that haven't filled a whole frame yet.
    private var pending = FloatArray(frameLen)
    private var pendingCount = 0

    // The last few quiet frames, kept so the first syllable isn't clipped.
    private val preRoll = ArrayDeque<FloatArray>()
    // Frames of the utterance being collected.
    private val frames = ArrayList<FloatArray>()

    private var inSpeech = false
    private var speechS = 0.0    // seconds of actual speech in this utterance
    private var segS = 0.0       // total length of this utterance so far
    private var silenceS = 0.0   // length of the current pause
    private var noise = 0.002f   // running estimate of background loudness

    private var clock = 0.0          // audio clock: seconds received so far
    private var lastEnd: Double? = null
    private var segStart = 0.0
    private var segNewPara = true

    /** Add newly received mono samples (-1..1). */
    fun feed(samples: FloatArray, count: Int = samples.size) {
        var i = 0
        while (i < count) {
            val take = min(frameLen - pendingCount, count - i)
            System.arraycopy(samples, i, pending, pendingCount, take)
            pendingCount += take
            i += take
            if (pendingCount == frameLen) {
                processFrame(pending.copyOf())
                pendingCount = 0
            }
        }
    }

    /**
     * Account for time when the device delivered nothing at all (some
     * phones deliver no data while nothing is playing). During speech we
     * feed real silence so the pause is noticed; otherwise we just advance
     * the clock.
     */
    fun feedSilence(seconds: Double) {
        if (inSpeech) feed(FloatArray((rate * seconds).toInt()))
        else clock += seconds
    }

    /** Send whatever is still being collected (when the user presses Stop). */
    fun flush() {
        if (inSpeech) finish(continued = false)
    }

    private fun processFrame(f: FloatArray) {
        clock += FRAME_S
        var sum = 0.0
        for (x in f) sum += x * x
        val rms = sqrt(sum / f.size).toFloat()
        val threshold = max(MIN_THRESHOLD, noise * 3f)

        if (rms > threshold) {
            // ---- Speech ----
            if (!inSpeech) {
                inSpeech = true
                frames.clear()
                frames.addAll(preRoll)
                speechS = 0.0
                segS = 0.0
                segStart = max(0.0, clock - FRAME_S * frames.size)
                segNewPara = lastEnd == null || clock - lastEnd!! > PARAGRAPH_GAP_S
            }
            frames.add(f)
            speechS += FRAME_S
            segS += FRAME_S
            silenceS = 0.0
        } else if (!inSpeech) {
            // ---- Quiet, between utterances: learn the background noise ----
            noise = 0.95f * noise + 0.05f * rms
            preRoll.addLast(f)
            if (preRoll.size > PREROLL_FRAMES) preRoll.removeFirst()
            return
        } else {
            // ---- A pause inside an utterance ----
            frames.add(f)
            segS += FRAME_S
            silenceS += FRAME_S
            if (silenceS >= END_SILENCE_S) {
                finish(continued = false); return
            }
            if (segS >= SOFT_MAX_S && silenceS >= SOFT_SILENCE_S) {
                finish(continued = true); return
            }
        }
        // Safety net: never exceed Whisper's 30-second window.
        if (segS >= HARD_MAX_S) finish(continued = true)
    }

    private fun finish(continued: Boolean) {
        val silenceAtEnd = silenceS
        if (speechS >= MIN_SPEECH_S && frames.isNotEmpty()) {
            val joined = FloatArray(frames.sumOf { it.size })
            var o = 0
            for (fr in frames) { System.arraycopy(fr, 0, joined, o, fr.size); o += fr.size }
            onUtterance(Utterance(resample(joined, rate), segNewPara, segStart))
        }
        inSpeech = false
        frames.clear()
        preRoll.clear()
        silenceS = 0.0
        if (continued) {
            // Long stretch cut mid-flow: keep collecting, same paragraph.
            inSpeech = true
            speechS = 0.0
            segS = 0.0
            segStart = clock
            segNewPara = false
        } else {
            lastEnd = clock - silenceAtEnd
        }
    }
}

/**
 * Change the sample rate of [audio] to [dstRate] by linear interpolation,
 * which is plenty for speech recognition.
 */
fun resample(audio: FloatArray, srcRate: Int, dstRate: Int = WHISPER_RATE): FloatArray {
    if (srcRate == dstRate || audio.isEmpty()) return audio
    val nOut = (audio.size.toLong() * dstRate / srcRate.toDouble()).roundToInt()
    if (nOut <= 1) return FloatArray(max(nOut, 0)) { audio[0] }
    val out = FloatArray(nOut)
    val step = (audio.size - 1).toDouble() / (nOut - 1)
    for (i in 0 until nOut) {
        val pos = i * step
        val j = pos.toInt()
        val frac = (pos - j).toFloat()
        out[i] = if (j + 1 < audio.size) audio[j] * (1 - frac) + audio[j + 1] * frac else audio[j]
    }
    return out
}

/** Format seconds as "mm:ss", or "h:mm:ss" past one hour. */
fun formatClock(seconds: Double): String {
    val total = seconds.toInt()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

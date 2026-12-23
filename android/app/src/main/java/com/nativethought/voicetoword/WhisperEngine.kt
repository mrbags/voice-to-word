// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import java.io.Closeable

/**
 * Kotlin side of the bridge to whisper.cpp (see src/main/cpp/vtw_jni.cpp).
 *
 * Loading a model takes a second or two and uses as much memory as the model
 * file's size, so one engine is created per recording session and closed
 * at the end.
 *
 * Not thread-safe: call [transcribe] from one thread at a time (the app uses a
 * single transcription thread).
 */
class WhisperEngine private constructor(private var handle: Long, private val language: String?) :
    Closeable {

    /** Transcribe 16 kHz mono audio. Returns the text, or null if Whisper failed. */
    fun transcribe(samples: FloatArray, prompt: String?): String? {
        check(handle != 0L) { "engine closed" }
        return nativeTranscribe(handle, samples, language, prompt, THREADS)
    }

    override fun close() {
        if (handle != 0L) {
            nativeFree(handle)
            handle = 0L
        }
    }

    companion object {
        init {
            System.loadLibrary("vtw")
        }

        /**
         * Phones have 6-8 cores of mixed speeds; Whisper runs best on about
         * four, leaving the rest for recording and the screen.
         */
        val THREADS: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        /**
         * Load a model file. English-only models (names ending in ".en") get
         * language "en"; multilingual ones let Whisper detect the language.
         * @throws IllegalStateException if the file can't be loaded
         */
        fun load(modelPath: String, englishOnly: Boolean): WhisperEngine {
            val h = nativeLoad(modelPath)
            check(h != 0L) { "Couldn't load the speech model. Try deleting it in Settings and downloading again." }
            return WhisperEngine(h, if (englishOnly) "en" else null)
        }

        /** What whisper.cpp detected about the processor (for troubleshooting). */
        fun systemInfo(): String = nativeSystemInfo()

        @JvmStatic private external fun nativeLoad(path: String): Long
        @JvmStatic private external fun nativeFree(handle: Long)
        @JvmStatic private external fun nativeTranscribe(
            handle: Long, samples: FloatArray, language: String?, prompt: String?, threads: Int,
        ): String?
        @JvmStatic private external fun nativeSystemInfo(): String
    }
}

// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The Whisper models offered in the "Accuracy" menu.
 *
 * These are whisper.cpp's "quantized" (q5_1) models: compressed to about a
 * third of their original size with practically no loss of accuracy, which
 * matters on a phone. Each is downloaded once, on first use, from the
 * official whisper.cpp model collection on Hugging Face.
 */
enum class WhisperModel(
    val id: String,
    val label: String,
    val note: String,
    val fileName: String,
    val bytes: Long,
    val englishOnly: Boolean,
) {
    TINY_EN("tiny.en", "Fast", "fastest, least accurate", "ggml-tiny.en-q5_1.bin", 32_166_155, true),
    BASE_EN("base.en", "Balanced", "recommended for computer voices", "ggml-base.en-q5_1.bin", 59_721_011, true),
    SMALL_EN("small.en", "Accurate", "slower, very accurate", "ggml-small.en-q5_1.bin", 190_098_681, true),
    BASE("base", "Any language", "detects the language", "ggml-base-q5_1.bin", 59_707_625, false);

    val url: String get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$fileName"
    val sizeLabel: String get() = "${bytes / 1_000_000} MB"

    companion object {
        val DEFAULT = BASE_EN
        fun fromId(id: String?): WhisperModel = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/** Where models are kept, and how they are downloaded. */
object ModelStore {

    private fun dir(context: Context) = File(context.filesDir, "models").apply { mkdirs() }

    fun file(context: Context, model: WhisperModel) = File(dir(context), model.fileName)

    /** True if the model has been downloaded completely. */
    fun isDownloaded(context: Context, model: WhisperModel): Boolean =
        file(context, model).let { it.isFile && it.length() == model.bytes }

    /** Delete a downloaded model (to free space). */
    fun delete(context: Context, model: WhisperModel) {
        file(context, model).delete()
    }

    /**
     * Download [model] if it isn't already here.
     *
     * The download goes to a ".part" file that is renamed only once complete,
     * so an interrupted download is never mistaken for a working model.
     *
     * @param onProgress called with 0..1 as the download proceeds
     * @param cancelled checked regularly; return true to give up
     * @return the model file
     * @throws IOException if the download fails or is cancelled
     */
    fun ensure(
        context: Context,
        model: WhisperModel,
        onProgress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ): File {
        val target = file(context, model)
        if (isDownloaded(context, model)) return target
        val part = File(target.path + ".part")
        part.delete()

        val conn = (URL(model.url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true   // Hugging Face redirects to its download servers
            connectTimeout = 20_000
            readTimeout = 60_000
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IOException("Download failed (HTTP ${conn.responseCode}). Check your internet connection.")
            }
            var done = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) throw IOException("Download cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        onProgress((done.toFloat() / model.bytes).coerceAtMost(1f))
                    }
                }
            }
            if (part.length() != model.bytes) {
                throw IOException("The download was incomplete. Please try again.")
            }
            if (!part.renameTo(target)) throw IOException("Couldn't save the model.")
            return target
        } finally {
            conn.disconnect()
            part.delete()
        }
    }
}

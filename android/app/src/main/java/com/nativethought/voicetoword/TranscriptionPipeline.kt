// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

/**
 * Turns utterances into text, one at a time, the same way the desktop app's
 * transcriber thread does.
 *
 * Whisper is given a "prompt" before each utterance:
 *   * the "Words to expect" as a short punctuated sentence,
 *     "Glossary: Kehinde Wiley, Nasher." (testing on the desktop showed the
 *     names are then spelled right and full stops are kept), followed by
 *   * the last ~200 characters of the transcript, so spelling and
 *     punctuation stay consistent from one utterance to the next.
 *
 * This class has no Android dependencies, so it is covered by the plain
 * unit tests; the speech engine is passed in as a function.
 *
 * @param transcribe runs Whisper: (16 kHz audio, prompt or null) -> text, or null on failure
 * @param words the user's "Words to expect", comma-separated
 * @param onText receives each piece of text with its paragraph flag and start time
 */
class TranscriptionPipeline(
    private val transcribe: (FloatArray, String?) -> String?,
    words: String,
    private val onText: (text: String, newParagraph: Boolean, startSeconds: Double) -> Unit,
) {
    private val glossary: String = glossaryFor(words)
    private var tail = ""   // end of the transcript so far

    /** Transcribe one utterance and pass on the text (if any). */
    fun process(u: Utterance) {
        val prompt = listOf(glossary, tail).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
        val text = transcribe(u.audio, prompt)?.trim().orEmpty()
        if (text.isEmpty()) return
        onText(text, u.newParagraph, u.startSeconds)
        tail = (if (tail.isEmpty()) text else "$tail $text").takeLast(TAIL_CHARS).trimStart()
    }

    companion object {
        const val TAIL_CHARS = 200

        /** Tidy the "Words to expect" box into "A, B, C" ("" if empty). */
        fun cleanWords(raw: String): String =
            raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

        /** "Glossary: A, B, C." for Whisper's prompt, or "" if there are no words. */
        fun glossaryFor(raw: String): String =
            cleanWords(raw).let { if (it.isEmpty()) "" else "Glossary: $it." }
    }
}

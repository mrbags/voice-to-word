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
 * After Whisper answers, near-misses of the expected words are corrected
 * ([correctSpellings]): the desktop app's Whisper library has a "hotwords"
 * option that enforces those spellings, but whisper.cpp doesn't, and in
 * testing it sometimes wrote "Nashier" for "Nasher" despite the glossary.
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
    private val terms: List<String> = cleanWords(words).split(", ").filter { it.isNotEmpty() }
    private var tail = ""   // end of the transcript so far

    /** Transcribe one utterance and pass on the text (if any). */
    fun process(u: Utterance) {
        val prompt = listOf(glossary, tail).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
        val text = correctSpellings(transcribe(u.audio, prompt)?.trim().orEmpty(), terms)
        if (text.isEmpty()) return
        onText(text, u.newParagraph, u.startSeconds)
        tail = (if (tail.isEmpty()) text else "$tail $text").takeLast(TAIL_CHARS).trimStart()
    }

    companion object {
        const val TAIL_CHARS = 200

        /** Tidy the "Words to expect" box into "A, B, C" ("" if empty). */
        fun cleanWords(raw: String): String =
            raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

        /**
         * Replace near-misses of the expected [terms] in [text] with the
         * expected spelling ("Nashier Museum" -> "Nasher Museum" when "Nasher"
         * is expected).
         *
         * To avoid "correcting" ordinary words, a stretch of the text (as
         * many words as the term has) is only replaced when:
         *  * the term has at least 4 letters,
         *  * the first letters match ("Washer" never becomes "Nasher"), and
         *  * it differs by at most 1 letter, or 1 per 5 letters for long terms
         *    (counting insertions, deletions and substitutions).
         * Punctuation around the words is kept.
         */
        fun correctSpellings(text: String, terms: List<String>): String {
            if (text.isEmpty() || terms.isEmpty()) return text
            val words = text.split(' ').toMutableList()
            for (term in terms) {
                val termWords = term.split(' ').filter { it.isNotEmpty() }
                val target = letters(term)
                if (target.replace(" ", "").length < 4) continue
                val allowed = maxOf(1, target.length / 5)
                var i = 0
                while (i + termWords.size <= words.size) {
                    val window = words.subList(i, i + termWords.size)
                    val found = letters(window.joinToString(" "))
                    if (found.isNotEmpty() && found != target && found[0] == target[0] &&
                        editDistance(found, target, allowed) <= allowed) {
                        // Keep punctuation before the first word and after the last.
                        val lead = window.first().takeWhile { !it.isLetterOrDigit() }
                        val trail = window.last().takeLastWhile { !it.isLetterOrDigit() }
                        val replacement = (lead + term + trail).split(' ')
                        repeat(termWords.size) { words.removeAt(i) }
                        words.addAll(i, replacement)
                        i += replacement.size
                    } else i++
                }
            }
            return words.joinToString(" ")
        }

        /** Lower-case letters, digits and single spaces only. */
        private fun letters(s: String): String =
            s.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
                .split(' ').filter { it.isNotEmpty() }.joinToString(" ")

        /** Levenshtein distance, giving up early once it exceeds [limit]. */
        private fun editDistance(a: String, b: String, limit: Int): Int {
            if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                var rowMin = cur[0]
                for (j in 1..b.length) {
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                    rowMin = minOf(rowMin, cur[j])
                }
                if (rowMin > limit) return limit + 1
                prev = cur
            }
            return prev[b.length]
        }

        /** "Glossary: A, B, C." for Whisper's prompt, or "" if there are no words. */
        fun glossaryFor(raw: String): String =
            cleanWords(raw).let { if (it.isEmpty()) "" else "Glossary: $it." }
    }
}

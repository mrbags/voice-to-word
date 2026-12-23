// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.

package com.nativethought.voicetoword

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Where the audio comes from. */
enum class Source(val label: String) {
    PHONE("Phone audio"),
    MIC("Microphone"),
    FILE("Audio file"),
}

/** What the current (or last) session is doing. */
enum class Phase { IDLE, PREPARING, RUNNING, STOPPING, DONE, ERROR }

/** Everything the screen shows about a session. */
data class SessionState(
    val phase: Phase = Phase.IDLE,
    val source: Source = Source.PHONE,
    /** One line for the status area ("Listening…", "Downloading model 40%"). */
    val status: String = "",
    /** 0..1 for a progress bar (model download, file), or null for none. */
    val progress: Float? = null,
    /** The transcript so far, paragraphs separated by blank lines. */
    val transcript: String = "",
    /** The saved Word document, once created. */
    val documentUri: Uri? = null,
    /** Where it is, in words ("Documents/Voice-to-Word/Transcript_….docx"). */
    val documentLabel: String = "",
) {
    val isActive: Boolean get() = phase == Phase.PREPARING || phase == Phase.RUNNING || phase == Phase.STOPPING
}

/**
 * The shared state of the current session.
 *
 * The [TranscriptionService] (which does the work) updates it, and the screen
 * ([MainActivity]) watches it, so the screen shows the right thing even if it
 * was closed and reopened while recording continued in the background.
 */
object Session {
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state

    fun update(change: (SessionState) -> SessionState) = _state.update(change)
}

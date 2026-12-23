// vtw_jni.cpp - the bridge between the Kotlin app and whisper.cpp
// ================================================================
//
// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
// GPLv3 or later; see the LICENSE file.
//
// Kotlin can't call C++ directly, so Android uses JNI ("Java Native
// Interface"): each function below has a special name that ties it to a
// method of the Kotlin class com.nativethought.voicetoword.WhisperEngine.
//
// The Kotlin side owns all the app logic. This file only:
//   * loads a Whisper model file          (nativeLoad)
//   * transcribes a block of audio        (nativeTranscribe)
//   * frees the model                     (nativeFree)
//   * reports what the processor supports (nativeSystemInfo)
//
// The "context" handed to Kotlin is just the memory address of whisper.cpp's
// whisper_context, carried around as a Long.

#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>

#include "whisper.h"

#define LOG_TAG "VoiceToWord"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

// Convert a Kotlin String (may be null) to a C++ string.
std::string toStdString(JNIEnv *env, jstring s) {
    if (s == nullptr) return {};
    const char *chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}

// Send whisper.cpp's internal log messages to Android's log (adb logcat),
// which helps when diagnosing problems on a phone.
void logCallback(ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) LOGW("%s", text);
}

}  // namespace

extern "C" {

// Load a model file (e.g. ggml-base.en-q5_1.bin). Returns 0 on failure.
JNIEXPORT jlong JNICALL
Java_com_nativethought_voicetoword_WhisperEngine_nativeLoad(JNIEnv *env, jclass, jstring path) {
    whisper_log_set(logCallback, nullptr);
    std::string p = toStdString(env, path);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;   // phones: the CPU path is the reliable one
    whisper_context *ctx = whisper_init_from_file_with_params(p.c_str(), cparams);
    if (ctx == nullptr) LOGW("Failed to load model %s", p.c_str());
    return reinterpret_cast<jlong>(ctx);
}

// Free a model loaded with nativeLoad.
JNIEXPORT void JNICALL
Java_com_nativethought_voicetoword_WhisperEngine_nativeFree(JNIEnv *, jclass, jlong handle) {
    if (handle != 0) whisper_free(reinterpret_cast<whisper_context *>(handle));
}

// Transcribe one block of audio.
//
//   samples   16 kHz mono audio, floats between -1 and 1 (at most ~30 s,
//             which the Kotlin Segmenter guarantees)
//   language  "en" for English-only models, or null to let Whisper detect it
//   prompt    text to show Whisper first: the "Words to expect" glossary plus
//             the end of the transcript so far (null for none)
//   threads   how many processor cores to use
//
// Returns the recognised text, or null if whisper.cpp reported an error.
JNIEXPORT jstring JNICALL
Java_com_nativethought_voicetoword_WhisperEngine_nativeTranscribe(
        JNIEnv *env, jclass, jlong handle, jfloatArray samples, jstring language,
        jstring prompt, jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx == nullptr) return nullptr;

    // Copy the audio out of the Kotlin array.
    const jsize n = env->GetArrayLength(samples);
    std::vector<float> audio(n);
    env->GetFloatArrayRegion(samples, 0, n, audio.data());

    // Keep these alive until whisper_full() has finished with them.
    const std::string lang = toStdString(env, language);
    const std::string promptText = toStdString(env, prompt);

    // Beam search with 5 candidates, like the desktop app: it weighs several
    // possible wordings instead of committing to one word at a time. About
    // 40% slower than the simplest ("greedy") decoding, but more accurate on
    // names, and still faster than real time for speech on a modern phone.
    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
    params.beam_search.beam_size = 5;
    params.n_threads        = threads;
    params.translate        = false;
    params.language         = lang.empty() ? "auto" : lang.c_str();
    params.detect_language  = false;
    params.no_context       = true;    // each block stands alone (prompt gives context)
    params.single_segment   = false;
    params.no_timestamps    = false;
    params.suppress_blank   = true;
    params.print_progress   = false;
    params.print_realtime   = false;
    params.print_timestamps = false;
    params.print_special    = false;
    params.initial_prompt   = promptText.empty() ? nullptr : promptText.c_str();

    if (whisper_full(ctx, params, audio.data(), n) != 0) {
        LOGW("whisper_full failed");
        return nullptr;
    }

    // Join the recognised segments, skipping any Whisper itself judges to be
    // probably not speech (it sometimes "hears" words in noise).
    std::string text;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        if (whisper_full_get_segment_no_speech_prob(ctx, i) > 0.8f) continue;
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg == nullptr) continue;
        std::string s(seg);
        // Trim surrounding spaces.
        const auto start = s.find_first_not_of(' ');
        if (start == std::string::npos) continue;
        s = s.substr(start, s.find_last_not_of(' ') - start + 1);
        if (!text.empty()) text += ' ';
        text += s;
    }
    return env->NewStringUTF(text.c_str());
}

// A line describing what whisper.cpp detected (e.g. "NEON = 1 | ..."),
// shown in the app's About text and logged for troubleshooting.
JNIEXPORT jstring JNICALL
Java_com_nativethought_voicetoword_WhisperEngine_nativeSystemInfo(JNIEnv *env, jclass) {
    return env->NewStringUTF(whisper_print_system_info());
}

}  // extern "C"

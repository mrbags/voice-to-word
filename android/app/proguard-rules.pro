# Rules for the code shrinker (R8) in release builds.
# The native library (vtw_jni.cpp) finds these methods by their exact names,
# so they must not be renamed or removed.
-keep class com.nativethought.voicetoword.WhisperEngine {
    native <methods>;
}

# ============================================================================
#  Native build for the Android app: compiles whisper.cpp (the C++ version of
#  OpenAI's Whisper speech recognition, MIT licensed) and our small bridge to
#  Kotlin (vtw_jni.cpp) into one library, libvtw.so.
#
#  Part of Voice-to-Word Transcriber - Copyright (C) 2026 Danny M. Byers,
#  Native Thought. GPLv3 or later; see the LICENSE file.
# ============================================================================
cmake_minimum_required(VERSION 3.22)
project(vtw LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)

# --- Download a pinned release of whisper.cpp --------------------------------
# The checksum makes sure we build exactly the code we tested.
include(FetchContent)
FetchContent_Declare(
    whisper
    URL      https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v1.9.6.tar.gz
    URL_HASH SHA256=7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)

# Only the library: no examples, tests or command-line tools.
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
# Link whisper and its maths library (ggml) into our own .so.
set(BUILD_SHARED_LIBS      OFF CACHE BOOL "" FORCE)
# Use ggml's own thread pool rather than OpenMP (one less library to ship).
set(GGML_OPENMP            OFF CACHE BOOL "" FORCE)
# Build for every phone of this processor type, not just the build machine.
set(GGML_NATIVE            OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE            OFF CACHE BOOL "" FORCE)
FetchContent_MakeAvailable(whisper)

# --- Our library --------------------------------------------------------------
add_library(vtw SHARED vtw_jni.cpp)
target_link_libraries(vtw PRIVATE whisper log android)

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    # Smaller, faster library for release builds.
    target_compile_options(vtw PRIVATE -O3 -fvisibility=hidden)
    target_link_options(vtw PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
endif ()

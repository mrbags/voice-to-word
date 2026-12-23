// Gradle settings for the Voice-to-Word Android app.
// Part of Voice-to-Word Transcriber - Copyright (C) 2026 Danny M. Byers,
// Native Thought. GPLv3 or later; see ../LICENSE.

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VoiceToWord"
include(":app")

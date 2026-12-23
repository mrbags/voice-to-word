// Build settings for the Voice-to-Word Android app.
// Part of Voice-to-Word Transcriber - Copyright (C) 2026 Danny M. Byers,
// Native Thought. GPLv3 or later; see ../../LICENSE.

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.nativethought.voicetoword"
    compileSdk = 35
    // NDK used to compile whisper.cpp (C++) for phones.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.nativethought.voicetoword"
        // Android 10: the first version that lets apps record other apps'
        // audio (AudioPlaybackCapture), which "Phone audio" mode needs.
        minSdk = 29
        targetSdk = 35
        versionCode = (System.getenv("VTW_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VTW_VERSION_NAME") ?: "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // arm64-v8a: virtually every phone sold since 2017.
            // x86_64: the Android emulator, used by the automated tests.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    // Signing for release builds. GitHub supplies a private key from the
    // repository's secrets when one has been added (see ../signing/README.md),
    // so every build is signed the same way and installs as an update over the
    // last. Without one, the build is signed with the standard Android debug
    // key, which installs fine but can't update an earlier build signed with a
    // different key.
    signingConfigs {
        create("release") {
            val ks = System.getenv("VTW_KEYSTORE_FILE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("VTW_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("VTW_KEY_ALIAS")
                keyPassword = System.getenv("VTW_KEY_PASSWORD")
            } else {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            // Strip unused code and resources (mostly unused icons), which
            // makes the download several times smaller.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        jniLibs {
            // Store native libraries uncompressed and page-aligned, so the
            // phone can load them straight from the APK.
            useLegacyPackaging = false
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}

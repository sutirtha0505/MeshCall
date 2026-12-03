import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.meshcall"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.meshcall"
        minSdk = 29          // WifiP2pConfig.Builder (no-dialog Wi-Fi Direct join) needs API 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-mvp"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Debug-signed so the MVP can be side-loaded straight away. Replace for a real release.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        // Mesh/protocol tests run on the JVM; android.util.Log and SystemClock return defaults there.
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        // youtubedl-android unpacks its bundled Python from the native libs dir at runtime.
        jniLibs.useLegacyPackaging = true
        // A zip named .so so it ships with the native libs; not an ELF file, so don't try to strip it.
        jniLibs.keepDebugSymbols += "**/libpython.zip.so"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Music: yt-dlp (bundled Python) for YouTube search + audio download, Media3 for playback.
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("io.coil-kt:coil-compose:2.7.0") // cover images

    testImplementation("junit:junit:4.13.2")
}

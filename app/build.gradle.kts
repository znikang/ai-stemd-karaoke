plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ONNX Runtime native libs (keep in sync with ORT_VERSION in CMakeLists.txt),
// as in StemDJ: plain ORT for all ABIs; on arm64 the NPU comes from Qualcomm's
// QNN plugin execution provider plus the QNN runtime (HTP backend).
val ortVersion = "1.32.0"
val qnnPluginVersion = "2.8.0"  // com.qualcomm.qti:onnxruntime-android-qnn (plugin EP)
val qnnVersion = "2.52.0"       // com.qualcomm.qti:qnn-runtime
val ortNative: Configuration by configurations.creating { isTransitive = false }
val ortJniDir = layout.buildDirectory.dir("ortJniLibs")

val extractOrtNative by tasks.registering(Sync::class) {
    into(ortJniDir)
    from({ ortNative.filter { it.name.startsWith("onnxruntime-android-$ortVersion") }.map { zipTree(it) } }) {
        include("jni/arm64-v8a/libonnxruntime.so", "jni/x86_64/libonnxruntime.so")
    }
    from({ ortNative.filter { it.name.startsWith("onnxruntime-android-qnn") }.map { zipTree(it) } }) {
        include("jni/arm64-v8a/libonnxruntime_providers_qnn.so")
    }
    from({ ortNative.filter { it.name.startsWith("qnn-runtime") }.map { zipTree(it) } }) {
        // HTP (NPU) backend only, for Hexagon v73+ (Snapdragon 8 Gen 2 and newer).
        include(
            "jni/arm64-v8a/libQnnHtp.so",
            "jni/arm64-v8a/libQnnHtpPrepare.so",
            "jni/arm64-v8a/libQnnSystem.so",
            "jni/arm64-v8a/libQnnHtpV7*",
            "jni/arm64-v8a/libQnnHtpV8*",
        )
    }
    eachFile { path = path.removePrefix("jni/") }
    includeEmptyDirs = false
}

android {
    namespace = "com.znikang.karaoke"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.znikang.karaoke"
        minSdk = 26
        targetSdk = 35
        val commit = runCatching {
            val p = ProcessBuilder("git", "rev-parse", "--short=7", "HEAD").directory(rootDir).start()
            p.inputStream.bufferedReader().readText().trim().takeIf { p.waitFor() == 0 && it.isNotEmpty() }
        }.getOrNull() ?: "local"
        // Minutes since mid-2025: always grows, so a new build installs over the old one.
        versionCode = ((System.currentTimeMillis() / 60_000L) - 29_000_000L).toInt()
        val builtAt = String.format("%tm-%<td %<tH:%<tM", System.currentTimeMillis())
        versionName = "local $commit · $builtAt"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")  // phones, emulator
        }
        externalNativeBuild {
            cmake {
                // Oboe's prefab package requires the shared C++ runtime.
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    // Fixed debug key so every build installs over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        prefab = true // lets CMake find_package(oboe)
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Keep the model uncompressed in the APK so it copies out fast.
    androidResources {
        noCompress += listOf("onnx", "txt")
    }

    packaging {
        jniLibs {
            // Extract .so files on install: the Hexagon DSP loads the QNN skel
            // libraries by path (ADSP_LIBRARY_PATH), not from the APK.
            useLegacyPackaging = true
            // AGP may also pick up the .so CMake links against (same file).
            pickFirsts += "**/libonnxruntime.so"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(ortJniDir)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.google.oboe:oboe:1.9.3")
    // Walking animals on the stage (res/raw/*.json, made by tools/lottie).
    implementation("com.airbnb.android:lottie:6.4.0")
    ortNative("com.microsoft.onnxruntime:onnxruntime-android:$ortVersion@aar")
    ortNative("com.qualcomm.qti:onnxruntime-android-qnn:$qnnPluginVersion@aar")
    ortNative("com.qualcomm.qti:qnn-runtime:$qnnVersion@aar")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // SenseVoice arrives as sherpa-onnx's .tar.bz2: unpacked on the phone.
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}

tasks.named("preBuild") { dependsOn(extractOrtNative) }

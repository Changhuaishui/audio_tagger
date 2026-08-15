plugins {
    alias(libs.plugins.android.application)
    id("org.jetbrains.kotlin.android")
    alias(libs.plugins.kotlin.compose)
    id("kotlin-parcelize")
}

android {
    namespace = "com.example.tagger"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.tagger"
        minSdk = 33
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Only include arm64-v8a to reduce APK size
        // Most modern phones are arm64, this reduces ~100MB
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // Generate separate APKs for each ABI (optional - uncomment if needed)
    // This creates app-arm64-v8a-debug.apk (~130MB) and app-armeabi-v7a-debug.apk (~110MB)
    // splits {
    //     abi {
    //         isEnable = true
    //         reset()
    //         include("arm64-v8a", "armeabi-v7a")
    //         isUniversalApk = false
    //     }
    // }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    // 应用内无线 ADB：只封装 sync: 目录列举与只读文件流，不开放 shell 命令。
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")

    // Shizuku：以 ADB/root 身份访问 Android/data 私有媒体目录
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // JAudioTagger for audio metadata (MP3, FLAC, OGG, WAV)
    implementation("net.jthink:jaudiotagger:3.0.1")

    // mp4parser for M4A/MP4 metadata (iTunes-style tags)
    // JAudioTagger has issues writing M4A, so we use mp4parser instead
    implementation("org.mp4parser:isoparser:1.9.56")

    // FFmpegKit full-gpl - community fork with all encoders (AAC, libmp3lame, FLAC, libvorbis, etc.)
    // Package: com.antonkarpenko.ffmpegkit (note: different from arthenica's package name)
    implementation("com.antonkarpenko:ffmpeg-kit-full-gpl:1.1.0")

    // Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")

    // DataStore for preferences persistence
    implementation("androidx.datastore:datastore-preferences:1.0.0")

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended")

    // Media3 ExoPlayer
    implementation(libs.androidx.media3.exoplayer)

    // Palette for dynamic color extraction from album art
    implementation("androidx.palette:palette:1.0.0")

    // Pinyin4j for Chinese pinyin conversion (sensitive word detection)
    implementation(libs.pinyin4j)

    // Testing
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

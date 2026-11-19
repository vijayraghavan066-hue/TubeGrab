plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.vj.tubegrab"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vj.tubegrab"
        minSdk = 24
        targetSdk = 35
        // CI passes -PbuildNumber=<GitHub run number>; the in-app updater compares against it
        val buildNumber = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
        versionCode = buildNumber
        versionName = "1.4 (build $buildNumber)"
    }

    // yt-dlp ships a Python runtime per CPU type, so build one smaller APK per CPU type
    // (arm64-v8a fits almost every phone from the last ~8 years) + one universal APK
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    // Signing key comes from GitHub secrets and is never stored in this repo (README → "Signing key").
    // Without VJ_KEYSTORE (e.g. a local build) the release APK is left unsigned.
    val vjKeystore: String? = System.getenv("VJ_KEYSTORE")
    signingConfigs {
        create("vjapps") {
            if (vjKeystore != null) {
                storeFile = file(vjKeystore)
                storePassword = System.getenv("VJ_KEY_PASSWORD")
                keyAlias = "vjapps"
                keyPassword = System.getenv("VJ_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (vjKeystore != null) signingConfigs.getByName("vjapps") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true }

    // Media3 marks some player-building APIs as "unstable"; we use them knowingly
    lint { disable += "UnsafeOptInUsageError" }

    // youtubedl-android needs its native libs extracted to disk (= extractNativeLibs="true")
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    val ytdl = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$ytdl")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$ytdl")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // In-app streaming: player, HLS (Dailymotion / live), player UI, background + lock-screen controls
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")

    // Play on TV: Chromecast / Google TV over Wi-Fi
    implementation("com.google.android.gms:play-services-cast-framework:22.0.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")
}

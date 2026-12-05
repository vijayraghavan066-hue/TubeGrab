plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.vj.proshot"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vj.proshot"
        minSdk = 29
        targetSdk = 35
        // Same build number as the rest of the repo (CI passes -PbuildNumber)
        val buildNumber = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
        versionCode = buildNumber
        versionName = "1.7 (build $buildNumber)"
        // Phones only (drops x86 emulator libraries from the APK)
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // Signing key comes from GitHub secrets and is never stored in this repo (README → "Signing key").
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

    // Two apps from one codebase: ProShot, and ProShot Lab (test sessions + full logging).
    // Lab has its own app id so both can be installed side by side.
    flavorDimensions += "edition"
    productFlavors {
        create("full") {
            dimension = "edition"
            buildConfigField("boolean", "LAB", "false")
        }
        create("lab") {
            dimension = "edition"
            applicationIdSuffix = ".lab"
            buildConfigField("boolean", "LAB", "true")
        }
    }

    // Keep the release file names the in-app updater looks for
    applicationVariants.all {
        val variant = this
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                (if (variant.flavorName == "lab") "ProShotLab" else "ProShot") + "-${variant.buildType.name}.apk"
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
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

base { archivesName.set("ProShot") }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // Portrait mode: on-device person segmentation (no network, no Google Play services)
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
}

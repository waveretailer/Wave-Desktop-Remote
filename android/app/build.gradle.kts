plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Set by the GitHub build so every release gets a higher version number
val ciVersionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
val releaseKeystore = file("release.keystore")

android {
    namespace = "com.wavemedia.remote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wavemedia.remote"
        minSdk = 26          // Android 8.0 – covers almost all signage boxes / Android TV sticks
        targetSdk = 34
        versionCode = ciVersionCode
        versionName = "1.0.$ciVersionCode"

        // Default relay server (the Lightsail relay) – can be overridden at enrolment time.
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"https://waveremote.waveretailer.com\"")
    }

    buildFeatures { buildConfig = true }

    signingConfigs {
        // Sign with every scheme (like Kiosk Player): some signage installers reject v2-only APKs
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
        create("release") {
            if (releaseKeystore.exists()) {
                storeFile = releaseKeystore
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Falls back to the debug key when no release key secret is set, so the APK still installs
            signingConfig = if (releaseKeystore.exists()) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }

    // Compress native libraries and unpack them at install (like Kiosk Player).
    // Some vendor installers fail with "App not installed" on uncompressed, page-aligned libraries.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // WebSocket signalling + REST enrolment
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // WebRTC (prebuilt Google libwebrtc, maintained by Stream). Hardware H.264/VP8 encoding,
    // ScreenCapturerAndroid, NAT traversal (STUN/TURN), data channels.
    implementation("io.getstream:stream-webrtc-android:1.1.3")
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nuvio.tank"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nuvio.tank"
        minSdk = 21          // Fire OS 5 = Android 5.1 (API 22)
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"

        // Only package 32-bit ARM native libs (Conscrypt) to keep APK tiny for Fire Stick 2nd Gen
        ndk {
            abiFilters += listOf("armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    // Pinned API 21-compatible AndroidX libraries
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Modern TLS 1.2/1.3 + HTTP stack for Android 5.1 (no Google Play Services needed)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    // Lightweight image loader (accepts our custom Conscrypt OkHttpClient)
    implementation("io.coil-kt:coil:2.7.0")

    // Last Media3 release supporting minSdk = 21 (1.9.0+ requires API 23)
    val media3 = "1.8.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")

    // Embedded HTTP server for phone-based addon configuration
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
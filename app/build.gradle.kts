import java.awt.Color as AwtColor
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.net.URI
import javax.imageio.ImageIO

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nuvio.tank"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    val persistentDebugKeystore = file("debug.keystore")
    if (persistentDebugKeystore.exists()) {
        signingConfigs {
            getByName("debug") {
                storeFile = persistentDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    defaultConfig {

        applicationId = "com.nuvio.tank"
        minSdk = 21          // Fire OS 5.2.9.5 = Android 5.1 (API 22)
        targetSdk = 34
        versionCode = 8
        versionName = "0.7.5"
        multiDexEnabled = true


        val ytClientId = (System.getenv("YT_OAUTH_CLIENT_ID") ?: "").replace("\"", "\\\"")
        val ytClientSecret = (System.getenv("YT_OAUTH_CLIENT_SECRET") ?: "").replace("\"", "\\\"")
        buildConfigField("String", "YT_OAUTH_CLIENT_ID", "\"$ytClientId\"")
        buildConfigField("String", "YT_OAUTH_CLIENT_SECRET", "\"$ytClientSecret\"")
    }
}

    // Outputs a compact 32-bit armeabi-v7a APK specifically for Fire TV Stick (LY73PR)
    // plus a 64-bit arm64-v8a APK for modern Android phones
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

// Automatically ensures Mozilla CAs + Fire OS 5 raster PNG icon/banner exist for local & CI builds
val prepareFireOsResources by tasks.registering {
    doLast {
        System.setProperty("java.awt.headless", "true")

        // 1. Download Mozilla CA bundle if missing
        val rawDir = file("src/main/res/raw")
        rawDir.mkdirs()
        val caFile = file("src/main/res/raw/mozilla_cacerts.pem")
        if (!caFile.exists() || caFile.length() < 10_000L) {
            URI("https://curl.se/ca/cacert.pem").toURL().openStream().use { input ->
                caFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        // 2. Generate 192x192 ic_launcher.png and 320x180 ic_banner.png from assets/app-icon.*
        val outDir = file("src/main/res/drawable-xhdpi")
        outDir.mkdirs()
        val candidates = listOf(
            "assets/app-icon.png",
            "assets/app_icon.png",
            "assets/app-icon.jpg",
            "assets/app_icon.jpg",
            "assets/app-icon.jpeg",
            "assets/app_icon.jpeg"
        ).map { rootProject.file(it) }

        val srcFile = candidates.firstOrNull { it.exists() }
        val launcherOut = file("src/main/res/drawable-xhdpi/ic_launcher.png")
        val bannerOut = file("src/main/res/drawable-xhdpi/ic_banner.png")

        if (srcFile != null) {
            val src = ImageIO.read(srcFile)
            if (src != null) {
                val icon = BufferedImage(192, 192, BufferedImage.TYPE_INT_RGB)
                icon.createGraphics().apply {
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                    drawImage(src, 0, 0, 192, 192, null)
                    dispose()
                }
                ImageIO.write(icon, "PNG", launcherOut)

                val bgRgb = src.getRGB(2.coerceAtMost(src.width - 1), 2.coerceAtMost(src.height - 1))
                val banner = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB)
                banner.createGraphics().apply {
                    color = AwtColor(bgRgb)
                    fillRect(0, 0, 320, 180)
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                    drawImage(src, (320 - 180) / 2, 0, 180, 180, null)
                    dispose()
                }
                ImageIO.write(banner, "PNG", bannerOut)
                return@doLast
            }
        }

        // Fallback icon/banner if assets/app-icon.png is not present yet
        listOf(launcherOut to (192 to 192), bannerOut to (320 to 180)).forEach { (out, dim) ->
            val (w, h) = dim
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            img.createGraphics().apply {
                color = AwtColor(11, 12, 22)
                fillRect(0, 0, w, h)
                color = AwtColor(0, 229, 255)
                val s = (minOf(w, h) * 0.5).toInt()
                val x0 = (w - s) / 2
                val y0 = (h - s) / 2
                fillPolygon(intArrayOf(x0, x0 + s, x0), intArrayOf(y0, y0 + s / 2, y0 + s), 3)
                dispose()
            }
            ImageIO.write(img, "PNG", out)
        }
    }
}

tasks.named("preBuild") {
    dependsOn(prepareFireOsResources)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    implementation("androidx.multidex:multidex:2.0.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Modern TLS 1.2/1.3 + HTTP stack for Android 5.1
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    // Lightweight image loader
    implementation("io.coil-kt:coil:2.7.0")

    // Last Media3 release supporting minSdk = 21 + Jellyfin FFmpeg software audio decoder
    val media3 = "1.8.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.8.0+1")

    // Built-in ad-free YouTube search, trending & H.264 stream extraction
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")

    // Embedded HTTP server for phone setup
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Pure-Java QR code generator (offline, API 21 compatible)
    implementation("com.google.zxing:core:3.5.3")
}

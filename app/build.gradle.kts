plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.macvision.fridayphone"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.macvision.fridayphone"
        minSdk = 26
        targetSdk = 34
        versionCode = 94
        versionName = "0.41.0-realnumber"

        // In-call "Friday, tell Claude …" relay. The KEY is injected from a GitHub Actions secret at
        // build time (repo is PUBLIC → never hard-code it); empty on a local build, which just 403s.
        buildConfigField("String", "RELAY_URL", "\"https://jarvis-sms.mac-vision.com/relay\"")
        buildConfigField("String", "RELAY_KEY", "\"${System.getenv("RELAY_KEY") ?: ""}\"")
        // Hybrid STT: after the wake word, the command audio is POSTed here for Whisper-quality
        // transcription (noise-robust); Vosk stays the offline fallback. Key injected like RELAY_KEY.
        buildConfigField("String", "STT_URL", "\"https://friday-stt.mac-vision.com/stt\"")
        buildConfigField("String", "STT_KEY", "\"${System.getenv("FRIDAY_STT_KEY") ?: ""}\"")
        // "Hey Friday, mirror my laptop" → full-screen MJPEG of the laptop desktop. PRIMARY path is the
        // Cloudflare tunnel (works on ANY network, no VPN — like STT/relay; verified it streams MJPEG
        // without the TTFB cut). FALLBACK is the direct Tailscale IP (best quality when the VPN's on).
        // The viewer alternates between them on connection error. Key from FRIDAY_MIRROR_KEY secret.
        buildConfigField("String", "MIRROR_URL", "\"https://mirror.mac-vision.com/stream\"")
        buildConfigField("String", "MIRROR_URL_ALT", "\"http://100.84.145.57:8099/stream\"")
        buildConfigField("String", "MIRROR_KEY", "\"${System.getenv("FRIDAY_MIRROR_KEY") ?: ""}\"")
        // "Hey Friday, diagnose my car" emails the report through the A.C.E. backend (same endpoint the
        // web app uses; it archives + sends to Les's Yahoo). No secret — it only sends to the fixed owner.
        buildConfigField("String", "ACE_EMAIL_URL", "\"https://ace.mac-vision.com/api/email\"")
        // "Hey Friday, ask <anything>" → JARVIS's own brain (VULCAN router, keyless, OpenAI-class) → spoken
        // answer. Private + free; runs on Les's server, not a cloud assistant.
        buildConfigField("String", "ASK_URL", "\"https://vulcan.mac-vision.com/v1/complete\"")
        // "Hey Friday, hire a resident named X who does Y" → the Nova City hire API (token-gated, on CT242).
        // It creates a contained citizen via VULCAN and restarts the living city. Token from a GH Actions
        // secret (repo is PUBLIC → never hard-code it); empty on a local build, which the API then 401s.
        buildConfigField("String", "HIRE_URL", "\"https://novacity-hire.mac-vision.com/hire\"")
        buildConfigField("String", "HIRE_TOKEN", "\"${System.getenv("NOVA_HIRE_TOKEN") ?: ""}\"")
    }

    // Fixed signing key so every build has the SAME signature → updates install in place
    // (no uninstall), which keeps the accessibility service enabled and permissions granted.
    signingConfigs {
        getByName("debug") {
            storeFile = file("friday.keystore")
            storePassword = "fridaykey"
            keyAlias = "friday"
            keyPassword = "fridaykey"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sign release with the SAME stable key as debug → identical signature → still installs
            // in place over the debug build. Release is non-debuggable, which removes the OS
            // "Android App Compatibility / debuggable app" warning dialog.
            signingConfig = signingConfigs.getByName("debug")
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
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}

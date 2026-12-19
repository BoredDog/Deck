plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.nav.deck"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.nav.deck"
        minSdk = 34
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        // Smart polish's MediaPipe engine is ~27 MB per ABI; Deck only runs on arm64 phones.
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    // The scanner's model is memory-mapped straight from the APK, so it must be stored uncompressed.
    androidResources { noCompress += "tflite" }
}

// AndroidX, MediaPipe for Smart polish (on-device, no network), and Google Play services' document scanner and text
// recognition for Scan (thin clients: the code and models live in Play services, not the APK). No Material, no analytics.
//
// ML Kit's Google scanner and text reading need Google's datatransport uploader (transport-backend-cct): excluding it
// crashed the app with NoClassDefFoundError CCTDestination when opening Google's scanner (2026-12-19). It sends
// anonymous ML Kit usage counts to Google, not images or text.
// shortcut: kept for reliability; to drop it, every ML Kit call must first be proven not to touch CCTDestination.

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    // Scans the Mac's link code in Play services' own camera screen, so Deck needs no camera permission for it.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Deck's own scanner: CameraX for the camera, LiteRT from Play services (runtime and GPU delegate live there, not in
    // the APK) for the page-corner model in assets/.
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.android.gms:play-services-tflite-java:16.4.0")
    implementation("com.google.android.gms:play-services-tflite-gpu:16.4.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

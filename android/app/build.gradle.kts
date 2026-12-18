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
}

// AndroidX, MediaPipe for Smart polish (on-device, no network), and Google Play services' document scanner and text
// recognition for Scan (thin clients: the code and models live in Play services, not the APK). No Material, no analytics.
//
// ML Kit brings Google's datatransport, which sends anonymous usage logs to Google. transport-backend-cct is the part that
// uploads them (its manifest entry registers the only backend), so without it the logs have nowhere to go. The rest
// (transport-api/-runtime, firebase-components/-encoders) stays: ML Kit's classes call it directly, and dropping it would
// crash at runtime. What the Play services scanner process itself sends is outside the APK. Runtime behaviour must be
// checked on the phone (e.g. a scan with `adb logcat | grep -i transport` showing no upload).
configurations.all { exclude(group = "com.google.android.datatransport", module = "transport-backend-cct") }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

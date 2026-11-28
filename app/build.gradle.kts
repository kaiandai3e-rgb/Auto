plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.numbertap"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.numbertap"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // Real phones only (drops emulator-only x86 libs, ~halves the APK size)
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    // OCR model bundled inside the APK (works offline, no download on first run)
    implementation("com.google.mlkit:text-recognition:16.0.1")
}

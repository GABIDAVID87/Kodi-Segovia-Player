plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.segovia.kodiplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.segovia.kodiplayer"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0-tv"
        // KodiLib 1.0.0 incluye bibliotecas para ambas arquitecturas ARM.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging { jniLibs.useLegacyPackaging = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(files("libs/kodilib-1.0.0.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.tvprovider:tvprovider:1.1.0")
    implementation("com.google.code.gson:gson:2.11.0")
}

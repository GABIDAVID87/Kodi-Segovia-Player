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
        versionCode = 4
        versionName = "1.2.1-segovia-tv"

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
    // Motor de reproducción Kodi: se conserva sin modificaciones.
    implementation(files("libs/kodilib-1.0.0.aar"))

    // Interfaz Segovia TV portada desde Stv-vlc/application/cebolla-tv.
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.media:media:1.7.0")
    implementation("com.github.bumptech.glide:glide:4.16.0")

    // Funciones existentes del reproductor y recomendaciones Android TV.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.tvprovider:tvprovider:1.1.0")
    implementation("com.google.code.gson:gson:2.11.0")

    // Google Cast: descubrimiento de Chromecast y reproducción remota.
    implementation("com.google.android.gms:play-services-cast-framework:22.3.1")
}

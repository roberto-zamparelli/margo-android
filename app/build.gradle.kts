plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.robertozamparelli.margo"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.robertozamparelli.margo"
        minSdk = 29
        targetSdk = 36
        versionCode = 3 // raise by one at each release
        versionName = "0.3"
        ndk { abiFilters += "arm64-v8a" } // the MagicPad; keeps the APK small
    }
    // Release signing: the key comes from environment variables (GitHub Actions secrets,
    // see .github/workflows/release.yml); without them the release APK is left unsigned.
    val keystore = System.getenv("MARGO_KEYSTORE")
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("MARGO_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("MARGO_KEY_ALIAS")
            keyPassword = System.getenv("MARGO_KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        // With the key at hand, debug builds are signed with it too, so that they install
        // over the released app on the tablet (and vice versa).
        debug { if (keystore != null) signingConfig = signingConfigs.getByName("release") }
        release {
            // R8 shrinks the code from ~20 MB to a few MB; MuPDF is kept (proguard-rules.pro)
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // MuPDF: same engine as PyMuPDF on the desktop (AGPL)
    implementation("com.artifex.mupdf:fitz:1.28.5")
}

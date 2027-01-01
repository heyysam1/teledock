plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.teledock.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.teledock.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
        // All 15 UI languages are declared; en + bn are translated, the rest
        // fall back to English resources.
        resourceConfigurations += listOf(
            "en", "bn", "hi", "ur", "ar", "es", "fr", "de",
            "pt", "ru", "zh", "ja", "ko", "id", "tr"
        )
    }

    buildTypes {
        release {
            // The build handed to testers. A debug APK is debuggable and
            // unshrunk: Compose, the extended icon set, CameraX and ML Kit
            // all run unoptimized under the JIT, which is felt as tap delay
            // and jank even in a small app. Release turns on R8 shrinking
            // and optimization plus resource shrinking, and lets ART
            // AOT-compile from the bundled baseline profile.
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            // Signed with the debug key so the APK installs directly for
            // testing. This is not a distribution key: a real release
            // keystore must replace it before any public release, and
            // builds signed with a different debug key (a fresh CI runner
            // generates its own) cannot upgrade over an earlier install.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.noise.java)
    // Installs the baseline profiles bundled by Compose/Material3 (and
    // src/main/baseline-prof.txt) on first run, so startup and the first
    // taps are AOT-compiled instead of JIT-warmed. This matters for a
    // sideloaded APK, which gets no cloud profile from Play.
    implementation(libs.androidx.profileinstaller)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

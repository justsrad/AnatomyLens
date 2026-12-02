import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Read optional GEMINI_API_KEY from local.properties so developers do not commit secrets.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}
val geminiApiKey = localProperties.getProperty("GEMINI_API_KEY", "")
    .trim()
    .trim('"')
    .replace("\"", "\\\"")

android {
    namespace = "com.example.anatomylens"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.anatomylens"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        // Expose optional build-time Gemini API key via BuildConfig.GEMINI_API_KEY.
        buildConfigField("String", "GEMINI_API_KEY", "\"$geminiApiKey\"")

        // Pixel-only for now; drops the x86/armv7 MediaPipe binaries (~90 MB) from the APK.
        ndk { abiFilters += "arm64-v8a" }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
        debug {
            // Keep debug symbols for better debugging
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
    packagingOptions {
        // Exclude duplicate or unnecessary files
        pickFirsts += listOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/LICENSE")
        // Exclude unnecessary resources
        merges += listOf("META-INF/license.txt")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        // Needed to expose GEMINI_API_KEY from local.properties via BuildConfig.
        buildConfig = true
    }
    androidResources {
        // MediaPipe memory-maps the .task model bundles; keep them uncompressed.
        noCompress += "task"
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended")
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mediapipe.tasks.vision)
    implementation(libs.arcore)
    // Physically based renderer for the 3D anatomy, and its runtime material compiler.
    implementation(libs.filament.android)
    implementation(libs.filamat.android)
    // On-device Gemini Nano fallback via ML Kit GenAI Prompt API (no API key needed on supported Pixels).
    implementation(libs.mlkit.genai.prompt)
    
    // Memory leak detection (debug only)
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.12")
    
    testImplementation(libs.junit)
    // Provides real org.json implementation for JVM unit tests (Android stub throws on JVM).
    testImplementation("org.json:json:20240303")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
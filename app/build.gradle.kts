plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The on-device LLM (llama.cpp) is compiled only if you ran scripts/setup_llama.sh.
// Without it the app still builds and works with cloud providers; local models show "native engine missing".
val llamaPresent = file("src/main/cpp/llama.cpp/CMakeLists.txt").exists()

android {
    namespace = "app.commandcenter"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.commandcenter"
        minSdk = 26            // Android 8.0 (Galaxy S8+)
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("arm64-v8a") }   // Snapdragon 835 / Exynos 8895 are ARM64
        if (llamaPresent) {
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-O3", "-std=c++17")
                    arguments += listOf(
                        "-DANDROID_STL=c++_shared",
                        "-DGGML_NATIVE=OFF",
                        "-DGGML_OPENMP=OFF",
                        "-DLLAMA_CURL=OFF",
                        "-DCMAKE_C_FLAGS=-march=armv8-a",
                        "-DCMAKE_CXX_FLAGS=-march=armv8-a"
                    )
                }
            }
        }
    }

    if (llamaPresent) {
        externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so `assembleRelease` gives an installable APK for sideloading.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging {
        resources.excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.navigation:navigation-compose:2.8.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")   // PDF text extraction
}

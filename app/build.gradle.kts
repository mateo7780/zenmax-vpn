plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.kapt)
    alias(libs.plugins.kotlin.parcelize)
}

android {
    namespace = "com.zenmax.vpn"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.zenmax.vpn"
        minSdk = 26
        targetSdk = 34
        versionCode = 142
        versionName = "1.1.36"
        // Build identity: short git SHA baked at build time so exported logs
        // are attributable to the exact build under test.
        buildConfigField("String", "GIT_SHA", "\"" + providers.exec {
            commandLine("git", "rev-parse", "--short", "HEAD")
        }.standardOutput.asText.get().trim() + "\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
        // NOTE: no ndk.abiFilters here — splits.abi below owns ABI selection.
        // (AGP fails the build if both are set.)
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    // Per-ABI version codes so each APK updates correctly on its own track:
    // v7a = code*10+1, v8a = code*10+2 (v8a always wins on 64-bit devices).
    val abiVersionCodes = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2)
    applicationVariants.all {
        outputs.all {
            if (this is com.android.build.gradle.api.ApkVariantOutput) {
                val abi = filters.firstOrNull { it.filterType == "ABI" }?.identifier
                if (abi != null) {
                    versionCodeOverride = versionCode * 10 + (abiVersionCodes[abi] ?: 0)
                }
            }
        }
    }

    signingConfigs {
        // Real release key (removes the Play Protect "unknown developer/debug"
        // stigma of debug-signed APKs). CI restores app/zenmax-release.keystore
        // from the KEYSTORE_BASE64 secret; passwords come from env. Without the
        // file/passwords the build falls back to the debug key (local dev).
        // NOTE: switching debug→release signature forces ONE clean reinstall
        // for existing users (Android rejects signature changes as updates).
        create("releaseKey") {
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "zenmax-release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS") ?: "zenmax"
            keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            // Shrunk + compressed. Signed with the release key when present
            // (CI), otherwise debug key (local dev — same as before).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val ksFile = file(System.getenv("KEYSTORE_PATH") ?: "zenmax-release.keystore")
            signingConfig = if (ksFile.exists() && !System.getenv("KEYSTORE_PASSWORD").isNullOrEmpty()) {
                println("Signing release with RELEASE key")
                signingConfigs.getByName("releaseKey")
            } else {
                println("Signing release with DEBUG key (no keystore configured)")
                signingConfigs.getByName("debug")
            }
        }
        debug { isDebuggable = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.8" }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        // Compressed .so: smaller download, same install size (extractNativeLibs=true).
        jniLibs { useLegacyPackaging = false }
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    kapt(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}

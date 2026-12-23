plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.nielsync.forge"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.nielsync.alchemiconforge"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 4
        versionName = "1.3.0"
    }

    applicationVariants.all {
        val variant = this
        variant.outputs
            .map { it as com.android.build.gradle.internal.api.BaseVariantOutputImpl }
            .forEach { output ->
                val outputFileName = "AlchemiconForge-v${variant.versionName}.apk"
                output.outputFileName = outputFileName
            }
    }

    buildTypes {
        release {
            // No minify: ARSCLib 1.3.5 uses reflection and ships no consumer
            // ProGuard rules; keep R8 off and trim APK size via packaging below.
            isMinifyEnabled = false
            // Per machine convention: release builds target arm64 devices only.
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    packaging {
        resources {
            // ARSCLib bundles Android framework tables for API 22-35, but the
            // app only initializes framework 34 (PackBuilder.frameworkVersion).
            // Ship android-34 only; InternalFrameworks falls back to the
            // nearest bundled table, so the other 13 are dead weight (~2 MB).
            excludes += listOf(
                "/frameworks/android/android-22.apk",
                "/frameworks/android/android-23.apk",
                "/frameworks/android/android-24.apk",
                "/frameworks/android/android-25.apk",
                "/frameworks/android/android-26.apk",
                "/frameworks/android/android-27.apk",
                "/frameworks/android/android-28.apk",
                "/frameworks/android/android-29.apk",
                "/frameworks/android/android-30.apk",
                "/frameworks/android/android-31.apk",
                "/frameworks/android/android-32.apk",
                "/frameworks/android/android-33.apk",
                "/frameworks/android/android-35.apk"
            )
            // BouncyCastle's Picnic (post-quantum) lookup tables (~1.2 MB) are
            // only read by the Picnic engine; BKS keystore, X.509 certificate
            // building and APK signing never load them.
            excludes += listOf(
                "/org/bouncycastle/pqc/crypto/picnic/lowmcL1.bin.properties",
                "/org/bouncycastle/pqc/crypto/picnic/lowmcL3.bin.properties",
                "/org/bouncycastle/pqc/crypto/picnic/lowmcL5.bin.properties"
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

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)

    // Pack building / signing / installing
    implementation(libs.arscLib)
    implementation(libs.apksigner.compat)
    implementation(libs.ackpine.core)
    implementation(libs.ackpine.ktx)

    // Compose
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
}

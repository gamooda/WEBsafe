plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.websafe.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gamooda.websafe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.1"
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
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

    packaging {
        resources {
            excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.8.0-alpha01")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.camera:camera-core:1.8.0-alpha01")
    implementation("androidx.camera:camera-camera2:1.8.0-alpha01")
    implementation("androidx.camera:camera-lifecycle:1.8.0-alpha01")
    implementation("androidx.camera:camera-video:1.8.0-alpha01")
    implementation("androidx.camera:camera-view:1.8.0-alpha01")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
}

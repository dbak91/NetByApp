import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.netbyapp.firewall"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.netbyapp.firewall"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        val ksFile = rootProject.file("release-signing/NetByApp.keystore")
        val storePassFile = rootProject.file("release-signing/store-password.txt")
        val keyPassFile = rootProject.file("release-signing/key-password.txt")
        if (ksFile.exists() && storePassFile.exists() && keyPassFile.exists()) {
            create("release") {
                storeFile = ksFile
                storePassword = storePassFile.readText().trim()
                keyAlias = "netbyapp"
                keyPassword = keyPassFile.readText().trim()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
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
    // ZERO heavy UI/AndroidX/Compose dependencies — pure native Android SDK + Kotlin stdlib!
}

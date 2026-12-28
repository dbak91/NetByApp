import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uk.co.dbak91.netbyapp"
    compileSdk = 36

    defaultConfig {
        applicationId = "uk.co.dbak91.netbyapp"
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"
    }

    signingConfigs {
        val ksFile = rootProject.file("release-signing/netbyapp-release.p12")
        val pass = System.getenv("NETBYAPP_SIGNING_PASSWORD")
        if (ksFile.exists() && !pass.isNullOrBlank()) {
            create("release") {
                storeFile = ksFile
                storeType = "PKCS12"
                storePassword = pass
                keyAlias = "netbyapp-release"
                keyPassword = pass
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

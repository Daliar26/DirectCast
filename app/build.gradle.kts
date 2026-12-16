plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.util.Properties

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) load(keystorePropsFile.inputStream())
}

android {
    namespace = "com.directcast"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.directcast"
        minSdk = 29
        targetSdk = 34
        // CI supplies the monotonically increasing GitHub Actions run number.
        // Local builds remain installable over the first published version.
        versionCode = providers.gradleProperty("VERSION_CODE").orElse("5").get().toInt()
        versionName = "0.5.0"
    }

    signingConfigs {
        create("release") {
            val storePath = keystoreProps.getProperty("storeFile") ?: System.getenv("DIRECTCAST_KEYSTORE_PATH")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = keystoreProps.getProperty("storePassword") ?: System.getenv("DIRECTCAST_KEYSTORE_PASS")
                keyAlias = keystoreProps.getProperty("keyAlias") ?: System.getenv("DIRECTCAST_KEY_ALIAS")
                keyPassword = keystoreProps.getProperty("keyPassword") ?: System.getenv("DIRECTCAST_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val relConfig = signingConfigs.getByName("release")
            require(relConfig.storeFile != null) { "Release signing keystore is required." }
            signingConfig = relConfig
        }
        debug {
            val relConfig = signingConfigs.getByName("release")
            if (relConfig.storeFile != null) signingConfig = relConfig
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
}

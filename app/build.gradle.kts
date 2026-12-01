plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
val persistentKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
val persistentKeystoreFile = persistentKeystorePath?.takeIf { it.isNotBlank() }?.let { file(it) }

android {
    namespace = "com.example.lgwatchremote"
    compileSdk = 35
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        applicationId = "com.example.lgwatchremote"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("persistentDebug") {
            if (persistentKeystoreFile != null) {
                storeFile = persistentKeystoreFile
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (persistentKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("persistentDebug")
            }
        }
    }
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

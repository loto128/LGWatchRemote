plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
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

}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

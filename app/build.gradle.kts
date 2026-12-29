plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.pckapk"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.pckapk"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
}

dependencies {
    implementation("com.android.tools.build:apksig:8.7.3")
}

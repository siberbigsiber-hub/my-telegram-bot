plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.pckapk"
    compileSdk = 35

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    defaultConfig {
        applicationId = "com.example.pckapk"
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "3.1"
    }
}

dependencies {
    implementation("com.android.tools.build:apksig:8.7.3")
}

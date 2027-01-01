plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace  = "io.amarwave.test.calltest"
    compileSdk = 35
    defaultConfig {
        minSdk      = 24
        targetSdk   = 35
        versionCode = 1
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
}

dependencies { implementation(project(":")) }

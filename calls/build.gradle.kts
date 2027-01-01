plugins {
    id("com.android.library") version "8.7.2"
    id("com.android.application") version "8.7.2" apply false
    kotlin("android") version "1.9.25"
    `maven-publish`
}

group   = "com.github.amarwave"
version = "1.0.0"

android {
    namespace  = "io.amarwave.calls"
    compileSdk = 35

    defaultConfig { minSdk = 24 }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }

    testOptions { unitTests.isReturnDefaultValues = true }
    publishing { singleVariant("release") { withSourcesJar() } }
}

kotlin { explicitApi() }

dependencies {
    api("com.github.amarwave:amarwace-kotlin:1.7.0") {
        exclude("org.json", "json") // Android has it
    }
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    api("io.livekit:livekit-android:2.32.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
}

publishing {
    publications {
        create<MavenPublication>("release") {
            artifactId = "amarwave-kotlin-calls"
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("AmarWave Calls")
                description.set("Audio and video calls for Android with AmarWave")
                url.set("https://github.com/amarwave/amarwave-kotlin-calls")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
            }
        }
    }
}

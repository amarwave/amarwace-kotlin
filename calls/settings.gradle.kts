pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") // LiveKit takes the choice of the headset from there
    }
}
rootProject.name = "amarwave-kotlin-calls"

// Until the next version of the main package is out.
if (file("../src/main/kotlin/io/amarwave").exists()) {
    includeBuild("..") {
        dependencySubstitution {
            substitute(module("com.github.amarwave:amarwace-kotlin")).using(project(":"))
        }
    }
}

// The app of the test in the emulator, see testapp/android.sh.
if (System.getenv("JITPACK") == null && file("testapp").exists()) include(":testapp")

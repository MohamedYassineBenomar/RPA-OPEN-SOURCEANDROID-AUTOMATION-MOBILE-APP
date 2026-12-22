import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// A stand-in for a game, for the emulator test only. It is not part of RPA Console.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rpa.popuptest"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rpa.popuptest"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

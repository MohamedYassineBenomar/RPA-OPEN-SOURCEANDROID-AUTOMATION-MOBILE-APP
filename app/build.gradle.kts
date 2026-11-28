import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Builds are signed with the key in keystore/ so every build can be installed over the previous
// one. That key is public on purpose (see README). To sign with a private key instead, set
// RPA_KEYSTORE_FILE, RPA_KEYSTORE_PASSWORD, RPA_KEY_ALIAS and RPA_KEY_PASSWORD.
val keystoreFile: String? = System.getenv("RPA_KEYSTORE_FILE")

android {
    namespace = "com.rpa.console"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rpa.console"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("RPA_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("RPA_VERSION_NAME") ?: (findProperty("rpaVersionName") as String)
        ndk {
            // Phones are ARM. Pass -PrpaAbis=x86_64 to build for an emulator instead.
            abiFilters += ((findProperty("rpaAbis") as String?) ?: "arm64-v8a,armeabi-v7a").split(",")
        }
    }

    signingConfigs {
        create("shared") {
            if (keystoreFile != null) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("RPA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RPA_KEY_ALIAS")
                keyPassword = System.getenv("RPA_KEY_PASSWORD")
            } else {
                storeFile = rootProject.file("keystore/rpa-console.jks")
                storePassword = "rpaconsole"
                keyAlias = "rpaconsole"
                keyPassword = "rpaconsole"
            }
        }
    }

    buildTypes {
        release {
            // Shrinks the app and lets the optimiser inline the interpreter's hot paths.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("shared")
        }
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":engine"))
    // On-device text recognition for Region.read*(); the model ships inside the app.
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // Plain JVM tests for the parts of the app that do not need a device (the script library).
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

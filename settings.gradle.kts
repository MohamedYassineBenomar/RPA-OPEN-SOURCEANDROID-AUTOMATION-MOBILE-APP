pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "RpaConsole"
include(":engine", ":app")

// Only for the emulator test: a stand-in game that shows windows like the phone's own.
include(":popup-app")
project(":popup-app").projectDir = file("tools/e2e/popup-app")

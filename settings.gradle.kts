// Repositories are declared centrally here rather than per project, which is what
// FAIL_ON_PROJECT_REPOS below enforces.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

// Supplies the download URLs that `updateDaemonJvm` writes into gradle/gradle-daemon-jvm.properties,
// so Gradle can fetch the JDK named there if it isn't installed.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    // Fail rather than silently resolve from a repository a subproject declared for itself
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // JitPack serves ShieldControllerExtensions, which is not published to Maven Central
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "moonlight-android"
include(":app")

pluginManagement { // Configure repositories searched when resolving Gradle plugins
    repositories { // Declare ordered plugin repository sources
        google { // Resolve Android, Google, and AndroidX Gradle plugins from Google Maven
            content { // Restrict Google Maven queries strictly to Google/Android plugin groups for faster resolution
                includeGroupByRegex("com\\.android.*") // Match com.android.* plugin artifacts
                includeGroupByRegex("com\\.google.*") // Match com.google.* plugin artifacts
                includeGroupByRegex("androidx.*") // Match androidx.* plugin artifacts
            } // Close content filter block
        } // Close google repository block
        mavenCentral() // Resolve community Gradle plugins from Maven Central
        gradlePluginPortal() // Resolve official Gradle Plugin Portal artifacts
    } // Close pluginManagement repositories block
} // Close pluginManagement block

plugins { // Apply settings-level toolchain management plugins
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" // Enable automatic JDK toolchain discovery
} // Close settings plugins block

dependencyResolutionManagement { // Enforce centralized library dependency repositories across all modules
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS) // Disallow ad-hoc module-level repository declarations
    repositories { // Declare ordered Maven repositories for library dependencies
        google() // Google Maven repository for AndroidX, Compose, CameraX, ML Kit, and MediaPipe
        mavenCentral() // Maven Central repository for Kotlin coroutines, Apache POI, and OpenCV
        maven { url = uri("https://jitpack.io") } // JitPack repository for GitHub-hosted Android libraries
        maven { url = uri("https://repo.itextsupport.com/android") } // iText Android Maven repository
    } // Close dependency repositories block
} // Close dependencyResolutionManagement block

rootProject.name = "ScanOCR" // Define root Gradle project display name
include(":app") // Include primary Android application module :app

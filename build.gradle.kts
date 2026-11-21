// Top-level Gradle build file declaring shared plugins across all modules
plugins { // Configure root plugin versions without applying them directly to the root project
    alias(libs.plugins.android.application) apply false // Register Android Application Gradle Plugin from version catalog
    alias(libs.plugins.kotlin.compose) apply false // Register Kotlin Compose Compiler Gradle Plugin from version catalog
} // Close root plugins block

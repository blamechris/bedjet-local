// Every AGP and Kotlin Gradle plugin is declared here once, at one version, with
// `apply false`, so AGP 9's built-in Kotlin (:app) and the standalone
// org.jetbrains.kotlin.jvm plugin (:core) share a single KGP classloader.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose.compiler) apply false
}

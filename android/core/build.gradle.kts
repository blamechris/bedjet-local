plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.org.json)
}

tasks.test {
    useJUnit()

    // Shared protocol vectors live at <repo root>/tests/vectors. Declared as a task input
    // only when present, so the build does not fail while the file is absent.
    val vectors = rootProject.projectDir.parentFile.resolve("tests/vectors/protocol-vectors.json")
    if (vectors.exists()) {
        inputs.file(vectors).withPropertyName("protocolVectors")
    }
    systemProperty("bedjet.vectors", vectors.absolutePath)

    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        events("failed", "skipped")
    }
}

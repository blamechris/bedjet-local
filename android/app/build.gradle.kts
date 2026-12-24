import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose.compiler)
    // AGP 9 built-in Kotlin: org.jetbrains.kotlin.android is not applied.
}

// Release signing. The upload key and its passwords live OUTSIDE this repository, in a
// properties file named by BEDJET_KEYSTORE_PROPERTIES or, by default,
// ~/.config/bedjet-local/keystore.properties (keys: storeFile, storePassword, keyAlias,
// keyPassword). Nothing here has a default value for any of them. See docs/ANDROID-APP.md.
val keystorePropertiesFile: File = file(
    providers.environmentVariable("BEDJET_KEYSTORE_PROPERTIES").orNull
        ?: "${System.getProperty("user.home")}/.config/bedjet-local/keystore.properties",
)
val keystoreProperties: Properties? =
    if (keystorePropertiesFile.isFile) {
        Properties().apply { keystorePropertiesFile.inputStream().use { load(it) } }
    } else {
        null
    }
// The Gradle root is android/, one level under the repository root.
val repositoryRoot: File = rootDir.parentFile.canonicalFile

fun insideRepository(candidate: File): Boolean =
    candidate.canonicalFile.toPath().startsWith(repositoryRoot.toPath())

/** Why a release cannot be signed, or null when everything needed is present and outside the repo. */
fun releaseSigningProblem(): String? {
    val properties = keystoreProperties
        ?: return "No signing properties at ${keystorePropertiesFile.path}."
    if (insideRepository(keystorePropertiesFile)) {
        return "The signing properties file is inside the repository. Move it out."
    }
    for (key in listOf("storeFile", "storePassword", "keyAlias", "keyPassword")) {
        if (properties.getProperty(key).isNullOrBlank()) return "The signing properties file has no '$key'."
    }
    val store = File(properties.getProperty("storeFile"))
    if (!store.isAbsolute) return "storeFile must be an absolute path."
    if (!store.isFile) return "The keystore ${store.path} does not exist."
    if (insideRepository(store)) return "The keystore is inside the repository. Move it out."
    return null
}

android {
    namespace = "com.blamechris.bedjetlocal"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.blamechris.bedjetlocal"
        minSdk {
            version = release(31)
        }
        targetSdk {
            version = release(37)
        }
        // Each upload to Play needs a higher code: pass -PbedjetVersionCode=2, then 3, ...
        versionCode = (providers.gradleProperty("bedjetVersionCode").orNull ?: "1").let { given ->
            given.toIntOrNull()?.takeIf { it in 1..2_100_000_000 }
                ?: throw GradleException("-PbedjetVersionCode must be a whole number from 1 to 2100000000, not '$given'.")
        }
        versionName = "0.1.0"
    }

    signingConfigs {
        if (releaseSigningProblem() == null) {
            create("upload") {
                val properties = keystoreProperties!!
                storeFile = File(properties.getProperty("storeFile"))
                storePassword = properties.getProperty("storePassword")
                keyAlias = properties.getProperty("keyAlias")
                keyPassword = properties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("upload")
        }
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.core)
}

// A release artifact is signed with the upload key or not built at all: never unsigned,
// never with a debug key. Checked before any task runs.
gradle.taskGraph.whenReady {
    val buildsRelease = allTasks.any { task ->
        task.project == project && task.name.contains("Release") &&
            listOf("bundle", "assemble", "package", "sign").any { task.name.startsWith(it) }
    }
    if (buildsRelease) {
        releaseSigningProblem()?.let { problem ->
            throw GradleException("$problem Release builds need the upload key: see docs/ANDROID-APP.md, Part B.")
        }
    }
}

import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.carterfalls.gomemos"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "io.github.carterfalls.gomemos"
        minSdk = 26
        // Android 9 behaviour: Android 10+ lets an app run a program it downloaded only when it targets
        // API 28 or lower (as Termux does). The app downloads the official Memos build matching the user's server.
        targetSdk = 28
        versionCode = 1
        versionName = "1.0.0-beta.1"
        // Official Memos release builds exist for 64-bit ARM phones.
        ndk { abiFilters += "arm64-v8a" }
    }
    lint {
        // The old target level is deliberate (see targetSdk); it is a sideloaded app, not a Play Store one.
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi")
    }
    // Release signing comes from a keystore kept OUTSIDE Git (GOMEMOS_SIGNING = path to signing.properties).
    // Every update must use the same key, or Android forces an uninstall that would delete unsynced changes.
    val signingProps = providers.environmentVariable("GOMEMOS_SIGNING").orNull?.let { path ->
        Properties().apply { file(path).inputStream().use { load(it) } }.also { it["dir"] = file(path).parentFile }
    }
    signingConfigs {
        if (signingProps != null) create("release") {
            storeFile = (signingProps["dir"] as File).resolve(signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("password")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("password")
        }
    }
    buildTypes {
        getByName("debug") { applicationIdSuffix = ".debug" }
        getByName("release") {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            listOf("MEMOS_APP_RELEASES", "MEMOS_TEST_CURRENT", "MEMOS_TEST_PREVIOUS", "MEMOS_CONNECT_URL", "MEMOS_CONNECT_TOKEN").forEach { k -> System.getenv(k)?.let { v -> it.environment(k, v) } }
            it.outputs.upToDateWhen { false }
        }
    }
}

dependencies {
    implementation(project(":sync-core"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}

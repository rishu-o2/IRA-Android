import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

// The brain's Python code comes from an IRA-OS checkout. Set ira.os.dir in local.properties
// (for example E:/IRA/IRA-OS) or pass -PiraOsDir=...; the default is a sibling folder named IRA-OS.
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
val iraOsDir: File = rootProject.file(
    (findProperty("iraOsDir") as String?) ?: localProps.getProperty("ira.os.dir") ?: "../IRA-OS"
)

val syncIraOs by tasks.registering(Sync::class) {
    description = "Copies the IRA-OS brain (core/ and ira_os/) into the app."
    doFirst {
        check(iraOsDir.resolve("ira_os/android.py").isFile) {
            "IRA-OS not found at $iraOsDir. Set ira.os.dir in local.properties or pass -PiraOsDir=<path>."
        }
    }
    from(iraOsDir) {
        include("core/**", "ira_os/**", "requirements-android.txt")
        exclude("**/__pycache__/**", "**/*.pyc")
    }
    into(layout.buildDirectory.dir("ira-os"))
}

android {
    namespace = "com.ira.brain"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ira.brain"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Python 3.13 on Android supports only 64-bit devices.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        // Chaquopy needs a Python 3.13 on the build machine for pip. Set chaquopy.buildPython in
        // local.properties if it is not found automatically (CI installs one).
        localProps.getProperty("chaquopy.buildPython")?.let { buildPython(it) }
        pip { install("-r", "build/ira-os/requirements-android.txt") }
    }
    sourceSets { getByName("main") { srcDir("build/ira-os") } }
}

tasks.named("preBuild") { dependsOn(syncIraOs) }
tasks.matching { it.name.contains("Python", ignoreCase = true) || it.name.contains("Pip", ignoreCase = true) }
    .configureEach { if (name != syncIraOs.name) dependsOn(syncIraOs) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:okhttp:4.12.0")
}

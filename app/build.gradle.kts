plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.ira.device"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ira.device"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Vosk's native libraries: phones only (64- and 32-bit ARM); keeps the app ~20 MB smaller
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    // The wake-word model (Vosk small Indian English, Apache 2.0) is downloaded at build time,
    // not kept in git; see the voskModel task below.
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/vosk-assets"))
    androidResources { noCompress += "zip" }
}

// Fetches the Vosk model once into app/vosk-download (git-ignored) and packs it as an asset.
val voskModelName = "vosk-model-small-en-in-0.4"
val voskModel by tasks.registering {
    val cache = layout.projectDirectory.file("vosk-download/$voskModelName.zip")
    val out = layout.buildDirectory.file("generated/vosk-assets/vosk-model.zip")
    outputs.file(out)
    doLast {
        val cached = cache.asFile
        if (!cached.exists() || cached.length() < 30_000_000) {
            cached.parentFile.mkdirs()
            uri("https://alphacephei.com/vosk/models/$voskModelName.zip").toURL().openStream().use { input ->
                cached.outputStream().use { input.copyTo(it) }
            }
        }
        cached.copyTo(out.get().asFile, overwrite = true)
    }
}
tasks.named("preBuild") { dependsOn(voskModel) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // offline wake word ("IRA") and speech recognition
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

import java.net.URI
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// Release signing comes from keystore.properties, which is git-ignored.
// Without it, release builds fall back to the debug key so `assembleRelease`
// still produces an installable APK.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.meetdheeran.prism"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.meetdheeran.prism"
        // Android 12: RenderEffect blur, cross-window blur API, VoiceInteractionSession improvements.
        minSdk = 31
        targetSdk = 34
        versionCode = 3
        versionName = "3.0.0"
        vectorDrawables.useSupportLibrary = true
        // The app targets one phone (OnePlus 7, arm64). The on-device model engine ships 25-30 MB per
        // architecture, so the others are left out of the APK.
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; aidl = true; buildConfig = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    val bom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-util")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-service:2.8.6")
    implementation("androidx.navigation:navigation-compose:2.8.1")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.palette:palette-ktx:1.0.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")

    // Offline "Hey Prism" wake word (wake/WakeWordService). JNA is Vosk's own native bridge.
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")

    // On-device model (local/LocalLlm). A Java library, so it does not care about the pinned Kotlin version.
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
}

// The wake word needs Vosk's small English model (about 40 MB) inside the APK. It is too big for
// the repo, so the first build downloads it into src/main/assets (git-ignored). Without internet
// the build still succeeds and the app says the model is missing.
val wakeModelDir = layout.projectDirectory.dir("src/main/assets/model-en-us")
val fetchWakeModel by tasks.registering {
    val url = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    val marker = wakeModelDir.file("uuid").asFile
    val zip = layout.buildDirectory.file("wake-model.zip").get().asFile
    onlyIf { !marker.exists() }
    doLast {
        try {
            zip.parentFile.mkdirs()
            URI(url).toURL().openStream().use { input -> zip.outputStream().use { input.copyTo(it) } }
        } catch (e: Exception) {
            logger.warn("Wake-word model not downloaded (${e.message}). \"Hey Prism\" will say the model is missing; build again with internet to include it.")
            return@doLast
        }
        val target = wakeModelDir.asFile
        // The zip has one top folder (vosk-model-small-en-us-0.15/); the app wants its contents.
        ZipFile(zip).use { z ->
            for (entry in z.entries()) {
                val relative = entry.name.substringAfter('/', "")
                if (relative.isEmpty() || entry.isDirectory) continue
                val out = File(target, relative)
                check(out.canonicalPath.startsWith(target.canonicalPath + File.separator)) { "Unexpected path in model zip: ${entry.name}" }
                out.parentFile.mkdirs()
                z.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
            }
        }
        // Vosk copies the model out of the APK when this id changes.
        marker.writeText(UUID.randomUUID().toString())
    }
}
tasks.named("preBuild") { dependsOn(fetchWakeModel) }

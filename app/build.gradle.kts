import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.airdraw.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.airdraw.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // The MediaPipe model must NOT be compressed inside the APK.
    androidResources { noCompress += "task" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")

    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")
    implementation("androidx.annotation:annotation-experimental:1.4.1")

    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
}

// ---- Auto-download the hand landmarker model (~7.5 MB) on first build ----
val modelUrl =
    "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/latest/hand_landmarker.task"
val modelFile = layout.projectDirectory.file("src/main/assets/hand_landmarker.task").asFile

val downloadModel by tasks.registering {
    onlyIf { !modelFile.exists() || modelFile.length() < 1_000_000L }
    doLast {
        modelFile.parentFile.mkdirs()
        try {
            URL(modelUrl).openStream().use { input ->
                modelFile.outputStream().use { out -> input.copyTo(out) }
            }
        } catch (e: Exception) {
            modelFile.delete()
            throw GradleException(
                "Could not download hand_landmarker.task. Download it manually from\n$modelUrl\n" +
                    "and place it in app/src/main/assets/. Cause: ${e.message}"
            )
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(downloadModel) }

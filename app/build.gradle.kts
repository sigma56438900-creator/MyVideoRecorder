import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.myvideorecorder"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.myvideorecorder"
        minSdk = 26
        targetSdk = 35
        ndk { abiFilters += "arm64-v8a" }
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        noCompress += "onnx"
        noCompress += "ort"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}


 // Long-call tuned VoxLock weights are downloaded during the build and bundled for offline use.
 // They are intentionally not committed to the source repository.
 val voiceLockAssetsDir = layout.projectDirectory.dir("src/main/assets/voice_lock").asFile
 val voiceLockModelDownloads = listOf(
     "chunk_int8.ort" to "https://huggingface.co/YamiSukkehirho/voxlock-distill/resolve/main/x7-longcall-fd64x4-h256/final/chunk_int8.ort?download=true",
     "enroll_fp16.onnx" to "https://huggingface.co/YamiSukkehirho/voxlock-distill/resolve/main/x7-longcall-fd64x4-h256/final/enroll_fp16.onnx?download=true"
 )

 val downloadVoiceLockModels by tasks.registering {
     outputs.files(voiceLockModelDownloads.map { (name, _) -> File(voiceLockAssetsDir, name) })
     doLast {
         voiceLockAssetsDir.mkdirs()
         voiceLockModelDownloads.forEach { (name, url) ->
             val destination = File(voiceLockAssetsDir, name)
             if (destination.exists() && destination.length() > 1_000_000L) {
                 logger.lifecycle("Using cached VoxLock model: $name")
             } else {
                 val temporary = File(voiceLockAssetsDir, "$name.download")
                 temporary.delete()
                 val connection = URL(url).openConnection().apply {
                     connectTimeout = 30_000
                     readTimeout = 180_000
                     setRequestProperty("User-Agent", "MyVideoRecorder-Android-Build")
                 }
                 connection.getInputStream().use { input ->
                     temporary.outputStream().use { output -> input.copyTo(output) }
                 }
                 check(temporary.length() > 1_000_000L) {
                     "VoxLock model download was incomplete: $name"
                 }
                 if (destination.exists()) destination.delete()
                 check(temporary.renameTo(destination)) {
                     "Could not move downloaded VoxLock model into assets: $name"
                 }
                 logger.lifecycle("Downloaded VoxLock model: $name (${destination.length()} bytes)")
             }
         }
     }
 }

 tasks.named("preBuild").configure {
     dependsOn(downloadVoiceLockModels)
 }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.10.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.media3:media3-common:1.5.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

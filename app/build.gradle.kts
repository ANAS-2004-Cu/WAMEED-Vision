import java.net.URI
import java.security.MessageDigest

plugins {
    id("wameed.android.application")
}

val offlineModelUrl =
    "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite"
val offlineModelExpectedSha256 = "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b"
val modelCacheFile = rootProject.layout.projectDirectory.file(".gradle/wameed-models/efficientdet_lite0.tflite").asFile
val modelAssetFile = layout.projectDirectory.file("src/main/assets/models/efficientdet_lite0.tflite").asFile
val gradleIsOffline = gradle.startParameter.isOffline

tasks.register("provisionOfflineModels") {
    group = "wameed"
    description = "Provisions and SHA-256-verifies offline ML models into gitignored APK assets."
    outputs.upToDateWhen {
        modelAssetFile.exists() && sha256Hex(modelAssetFile) == offlineModelExpectedSha256
    }

    doLast {
        modelCacheFile.parentFile.mkdirs()
        if (!modelCacheFile.exists() || sha256Hex(modelCacheFile) != offlineModelExpectedSha256) {
            if (gradleIsOffline) {
                modelAssetFile.delete()
                throw GradleException(
                    "Offline build: verified model missing at ${modelCacheFile.absolutePath}. " +
                        "Run once online so the APK is never packaged without its detector.",
                )
            }

            val tmpFile = File(modelCacheFile.parentFile, "efficientdet_lite0.tflite.tmp")
            URI(offlineModelUrl).toURL().openStream().use { input ->
                tmpFile.outputStream().use { output -> input.copyTo(output) }
            }
            val actualSha = sha256Hex(tmpFile)
            if (actualSha != offlineModelExpectedSha256) {
                tmpFile.delete()
                throw GradleException(
                    "SHA-256 mismatch for efficientdet_lite0.tflite: expected=$offlineModelExpectedSha256, actual=$actualSha",
                )
            }
            if (modelCacheFile.exists()) {
                modelCacheFile.delete()
            }
            if (!tmpFile.renameTo(modelCacheFile)) {
                tmpFile.copyTo(modelCacheFile, overwrite = true)
                tmpFile.delete()
            }
        }

        val cachedSha = sha256Hex(modelCacheFile)
        if (cachedSha != offlineModelExpectedSha256) {
            throw GradleException(
                "Cached model SHA-256 mismatch: expected=$offlineModelExpectedSha256, actual=$cachedSha",
            )
        }
        modelAssetFile.parentFile.mkdirs()
        modelCacheFile.copyTo(modelAssetFile, overwrite = true)
        logger.lifecycle("Provisioned verified offline model (${modelAssetFile.length()} bytes) -> ${modelAssetFile.path}")
    }
}

// On-device speech recognition (Whisper through sherpa-onnx), downloaded once and verified like the detector.
val speechCacheDir = rootProject.layout.projectDirectory.dir(".gradle/wameed-models").asFile
val sherpaVersion = "1.13.4"
val sherpaRelease = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
val sherpaAar = layout.buildDirectory.file("speech/sherpa-onnx.aar")
val whisperAssetDir = layout.projectDirectory.dir("src/main/assets/models/whisper").asFile

fun verifiedDownload(url: String, sha256: String): File {
    val target = File(speechCacheDir, url.substringAfterLast('/'))
    if (target.exists() && sha256Hex(target) == sha256) return target
    if (gradleIsOffline) throw GradleException("Offline build: verified file missing at ${target.absolutePath}")
    target.parentFile.mkdirs()
    val tmp = File(target.parentFile, target.name + ".tmp")
    URI(url).toURL().openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
    val actual = sha256Hex(tmp)
    if (actual != sha256) {
        tmp.delete()
        throw GradleException("SHA-256 mismatch for ${target.name}: expected=$sha256, actual=$actual")
    }
    tmp.copyTo(target, overwrite = true)
    tmp.delete()
    return target
}

tasks.register("provisionSpeech") {
    group = "wameed"
    description = "Provisions the SHA-256-verified sherpa-onnx library and Whisper model."
    outputs.file(sherpaAar)
    outputs.dir(whisperAssetDir)
    doLast {
        verifiedDownload(
            "$sherpaRelease/v$sherpaVersion/sherpa-onnx-static-link-onnxruntime-$sherpaVersion.aar",
            "dc5ac19a28dee3bffc5e5a5d50cb6afa977703fc4a7ee535a308506990fdd295",
        ).copyTo(sherpaAar.get().asFile, overwrite = true)
        // The locally converted Egyptian model replaces the general one; shipping both would double the app.
        if (File(whisperAssetDir, "egyptian-small-encoder.int8.onnx").exists()) {
            fileTree(whisperAssetDir) { include("base-*") }.forEach { it.delete() }
            return@doLast
        }
        val archive = verifiedDownload(
            "$sherpaRelease/asr-models/sherpa-onnx-whisper-base.tar.bz2",
            "911b2083efd7c0dca2ac3b358b75222660dc09fb716d64fbfc417ba6c99ff3de",
        )
        copy {
            from(tarTree(resources.bzip2(archive))) {
                include("**/base-encoder.int8.onnx", "**/base-decoder.int8.onnx", "**/base-tokens.txt")
                eachFile { path = name }
                includeEmptyDirs = false
            }
            into(whisperAssetDir)
        }
    }
}

// Arabic and English reading data for Tesseract.
val ocrAssetDir = layout.projectDirectory.dir("src/main/assets/tessdata").asFile
val tessdataUrl = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0"

tasks.register("provisionOcr") {
    group = "wameed"
    description = "Provisions the SHA-256-verified Tesseract language data."
    outputs.dir(ocrAssetDir)
    doLast {
        mapOf(
            "ara" to "e3206d3dc87fd50c24a0fb9f01838615911d25168f4e64415244b67d2bb3e729",
            "eng" to "7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2",
        ).forEach { (language, sha) ->
            val name = "$language.traineddata"
            verifiedDownload("$tessdataUrl/$name", sha).copyTo(File(ocrAssetDir, name), overwrite = true)
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn("provisionSpeech", "provisionOcr")
}

tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) || it.name.contains("lint", ignoreCase = true)
}.configureEach {
    dependsOn("provisionSpeech", "provisionOcr")
}

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
        val buffer = ByteArray(8192)
        var read = stream.read(buffer)
        while (read >= 0) {
            if (read > 0) {
                digest.update(buffer, 0, read)
            }
            read = stream.read(buffer)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

tasks.named("preBuild").configure {
    dependsOn("provisionOfflineModels")
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn("provisionOfflineModels")
}

android {
    namespace = "com.wameed.vision"

    androidResources {
        noCompress += listOf("tflite", "onnx", "ogg")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    defaultConfig {
        applicationId = "com.wameed.vision"
        versionCode = 9
        versionName = "0.9.0"
        ndk {
            // Phones only; x86 ChromeOS would add another copy of the speech libraries.
            //noinspection ChromeOsAbiSupport
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation(files(sherpaAar).builtBy("provisionSpeech"))
    implementation(libs.tesseract4android)
    implementation(project(":core:common"))
    implementation(project(":core:contracts"))
    implementation(project(":core:domain"))
    implementation(project(":core:coordination"))
    implementation(project(":core:application"))
    implementation(project(":features:perception"))
    implementation(project(":features:spatial-safety"))
    implementation(project(":features:voice"))
    implementation(project(":features:memory"))
    implementation(project(":features:navigation"))
    implementation(project(":features:agent"))
    implementation(project(":presentation"))
    implementation(project(":adapters:android"))
    implementation(project(":adapters:ai-runtime"))
    implementation(project(":adapters:persistence"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.lifecycle.common)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(testFixtures(project(":core:common")))
}

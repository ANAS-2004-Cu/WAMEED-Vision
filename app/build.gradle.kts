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
                logger.warn(
                    "Offline build: cached model missing or checksum mismatch at ${modelCacheFile.absolutePath}; " +
                        "skipping download (CPU reference fallback stays active for host tests).",
                )
                if (modelAssetFile.exists() && sha256Hex(modelAssetFile) != offlineModelExpectedSha256) {
                    modelAssetFile.delete()
                }
                return@doLast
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
        noCompress += "tflite"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    defaultConfig {
        applicationId = "com.wameed.vision"
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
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

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
}

group = "com.wameed.vision.buildlogic"

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(libs.android.gradlePlugin)
    implementation(libs.kotlin.gradlePlugin)
    implementation(libs.detekt.gradlePlugin)
}

tasks {
    validatePlugins {
        enableStricterValidation = true
        failOnWarning = true
    }
}

gradlePlugin {
    plugins {
        register("wameedKotlinJvm") {
            id = "wameed.kotlin.jvm"
            implementationClass = "com.wameed.vision.buildlogic.KotlinJvmConventionPlugin"
        }
        register("wameedAndroidApplication") {
            id = "wameed.android.application"
            implementationClass = "com.wameed.vision.buildlogic.AndroidApplicationConventionPlugin"
        }
        register("wameedAndroidLibrary") {
            id = "wameed.android.library"
            implementationClass = "com.wameed.vision.buildlogic.AndroidLibraryConventionPlugin"
        }
    }
}

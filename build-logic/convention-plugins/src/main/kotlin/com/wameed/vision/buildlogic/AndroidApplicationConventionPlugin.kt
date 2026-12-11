package com.wameed.vision.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

/**
 * Shared convention plugin for the Android application shell module.
 */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.application")
        pluginManager.apply("org.jetbrains.kotlin.android")

        val compileSdkVersion = libs.findVersion("compileSdk").get().requiredVersion.toInt()
        val targetSdkVersion = libs.findVersion("targetSdk").get().requiredVersion.toInt()
        val minSdkVersion = libs.findVersion("minSdk").get().requiredVersion.toInt()

        extensions.configure<ApplicationExtension> {
            compileSdk = compileSdkVersion

            defaultConfig {
                minSdk = minSdkVersion
                targetSdk = targetSdkVersion
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }

            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_21
                targetCompatibility = JavaVersion.VERSION_21
            }

            lint {
                abortOnError = true
                warningsAsErrors = true
                checkReleaseBuilds = true
                // Toolchain and library versions are intentionally locked by WP-01.
                disable += setOf("AndroidGradlePluginVersion", "GradleDependency")
            }
        }

        extensions.configure<KotlinAndroidProjectExtension> {
            compilerOptions {
                jvmTarget.set(TARGET_JVM)
                configureStrictKotlinOptions()
            }
        }

        configureDetekt()
    }
}

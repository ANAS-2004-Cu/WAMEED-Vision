pluginManagement {
    includeBuild("build-logic/convention-plugins")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only for the Tesseract OCR library, which is published there.
        maven("https://jitpack.io") {
            content { includeGroup("cz.adaptech.tesseract4android") }
        }
    }
}

rootProject.name = "WAMEED-Vision"

include(":app")
include(":presentation")
include(":adapters:android")
include(":adapters:ai-runtime")
include(":adapters:persistence")
include(":features:perception")
include(":features:spatial-safety")
include(":features:voice")
include(":features:memory")
include(":features:navigation")
include(":features:agent")
include(":core:common")
include(":core:contracts")
include(":core:domain")
include(":core:coordination")
include(":core:application")

plugins {
    id("wameed.android.application")
}

android {
    namespace = "com.wameed.vision"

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

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(testFixtures(project(":core:common")))
}

plugins {
    id("wameed.kotlin.jvm")
}

dependencies {
    implementation(project(":core:common"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(testFixtures(project(":core:common")))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

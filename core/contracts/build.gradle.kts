plugins {
    id("wameed.kotlin.jvm")
}

dependencies {
    implementation(project(":core:common"))

    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(testFixtures(project(":core:common")))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

plugins {
    id("wameed.kotlin.jvm")
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:domain"))
    implementation(project(":core:coordination"))

    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(project(":core:contracts"))
    testImplementation(testFixtures(project(":core:common")))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

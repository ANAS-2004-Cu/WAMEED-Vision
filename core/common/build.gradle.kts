plugins {
    id("wameed.kotlin.jvm")
    `java-test-fixtures`
}

dependencies {
    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

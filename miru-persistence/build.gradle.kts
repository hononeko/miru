plugins {
    id("miru.kotlin-conventions")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":miru-core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.arrow.core)
    implementation(libs.arrow.fx.coroutines)
    implementation(libs.slf4j.api)
    implementation(libs.bundles.persistence)

    testFixturesApi(project(":miru-core"))
    testFixturesImplementation(libs.testcontainers)
    testFixturesImplementation(libs.testcontainers.postgresql)

    testImplementation(project(":miru-analytics"))
    testImplementation(project(":miru-runtime"))
    testImplementation(project(":miru-services"))
    testImplementation(testFixtures(project(":miru-core")))
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.logback.classic)
}

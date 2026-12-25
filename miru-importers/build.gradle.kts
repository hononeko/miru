plugins {
    id("miru.kotlin-conventions")
}

dependencies {
    implementation(project(":miru-core"))
    implementation(project(":miru-adapters"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.arrow.core)
    implementation(libs.arrow.fx.coroutines)
    implementation(libs.slf4j.api)
    implementation(libs.bundles.ktor.client)
    implementation(libs.sqlite.jdbc)

    testImplementation(testFixtures(project(":miru-core")))
    testImplementation(project(":miru-persistence"))
    testImplementation(testFixtures(project(":miru-persistence")))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.logback.classic)
}

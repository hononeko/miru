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
    implementation(libs.bundles.ktor.client)
    implementation(libs.ktor.serialization.kotlinx.json)

    testImplementation(testFixtures(project(":miru-core")))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.netty)
    testImplementation(libs.ktor.server.websockets)
    testImplementation(libs.logback.classic)
}

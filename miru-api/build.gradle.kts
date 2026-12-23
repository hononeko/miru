plugins {
    id("miru.kotlin-conventions")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":miru-core"))
    implementation(project(":miru-analytics"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.arrow.core)
    implementation(libs.arrow.fx.coroutines)
    implementation(libs.slf4j.api)
    implementation(libs.bundles.ktor.server)
    implementation(libs.bouncycastle.bcprov)

    testFixturesImplementation(project(":miru-core"))
    testFixturesImplementation(libs.kotlinx.serialization.json)
    testFixturesImplementation(libs.kotest.assertions.core)
    testFixturesImplementation(libs.ktor.server.test.host)

    testImplementation(testFixtures(project(":miru-core")))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.logback.classic)
}

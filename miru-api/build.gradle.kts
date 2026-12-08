plugins {
    id("miru.kotlin-conventions")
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

    testImplementation(libs.ktor.server.test.host)
}

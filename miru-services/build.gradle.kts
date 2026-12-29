plugins {
    id("miru.kotlin-conventions")
}

dependencies {
    implementation(project(":miru-core"))
    implementation(project(":miru-runtime"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.arrow.core)
    implementation(libs.arrow.fx.coroutines)
    implementation(libs.slf4j.api)

    testImplementation(testFixtures(project(":miru-core")))
}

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

    testFixturesApi(testFixtures(project(":miru-core")))
    testFixturesImplementation(libs.kotlinx.coroutines.core)

    testImplementation(testFixtures(project(":miru-core")))
}

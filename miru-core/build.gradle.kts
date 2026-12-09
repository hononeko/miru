plugins {
    id("miru.kotlin-conventions")
    `java-test-fixtures`
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.arrow.core)
    implementation(libs.arrow.fx.coroutines)
    implementation(libs.slf4j.api)

    testFixturesImplementation(libs.kotlinx.coroutines.core)
}

tasks.named<Test>("test") {
    // Checked for env-var documentation parity by AppConfigLoaderTest
    inputs.file(rootProject.layout.projectDirectory.file("docs/environment-variables.md")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file(".env.example")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(rootProject.layout.projectDirectory.file("miru-app/src/main/resources/logback.xml"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Checked against the payloads by WebhookRailTest
    inputs.file(rootProject.layout.projectDirectory.file("docs/webhooks.md")).withPathSensitivity(PathSensitivity.RELATIVE)
}

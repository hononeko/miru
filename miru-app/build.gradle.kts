plugins {
    id("miru.kotlin-conventions")
    alias(libs.plugins.shadow)
    application
}

dependencies {
    implementation(project(":miru-core"))
    implementation(project(":miru-auth"))
    implementation(project(":miru-analytics"))
    implementation(project(":miru-persistence"))
    implementation(project(":miru-adapters"))
    implementation(project(":miru-importers"))
    implementation(project(":miru-api"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.arrow.core)
    implementation(libs.arrow.fx.coroutines)
    implementation(libs.bundles.ktor.server)
    implementation(libs.bundles.ktor.client)
    implementation(libs.bundles.logging)
    implementation(libs.micrometer.registry.prometheus)

    testImplementation(testFixtures(project(":miru-core")))
    testImplementation(testFixtures(project(":miru-adapters")))
    testImplementation(testFixtures(project(":miru-api")))
    testImplementation(testFixtures(project(":miru-persistence")))
    testImplementation(libs.konsist)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.websockets)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
}

application {
    mainClass.set("app.hononeko.miru.ApplicationKt")
}

tasks.named<Test>("test") {
    // Checked for JSON parity and valid miru_* metrics by MiruMetricsServiceTest
    inputs.file(rootProject.layout.projectDirectory.file("docs/grafana/miru-dashboard.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("charts/miru/files/miru-dashboard.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    // Checked for module dependency boundaries by ArchitectureBoundaryTest
    inputs.file(rootProject.layout.projectDirectory.file("miru-importers/build.gradle.kts")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("miru-api/build.gradle.kts")).withPathSensitivity(PathSensitivity.RELATIVE)
    // Checked for env-var, logback, and webhook documentation parity by RepoDocumentationParityTest & HelmChartConfigParityTest
    inputs.file(rootProject.layout.projectDirectory.file("docs/environment-variables.md")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file(".env.example")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("docs/webhooks.md")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("charts/miru/templates/configmap.yaml")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("charts/miru/templates/secret.yaml")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("charts/miru/values.yaml")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("charts/miru/values.schema.json")).withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.shadowJar {
    archiveFileName.set("miru-all.jar")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    manifest {
        attributes["Implementation-Version"] = project.version.toString()
    }
}

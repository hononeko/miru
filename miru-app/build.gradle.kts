plugins {
    id("miru.kotlin-conventions")
    alias(libs.plugins.shadow)
    application
}

dependencies {
    implementation(project(":miru-core"))
    implementation(project(":miru-runtime"))
    implementation(project(":miru-services"))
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
    implementation(libs.micrometer.registry.prometheus) {
        // Avoid shading Google Protobuf via prometheus-metrics-exposition-formats; Miru scrapes text format only.
        exclude(group = "io.prometheus", module = "prometheus-metrics-exposition-formats")
    }
    implementation(libs.prometheus.metrics.exposition.textformats)

    testImplementation(testFixtures(project(":miru-core")))
    testImplementation(testFixtures(project(":miru-runtime")))
    testImplementation(testFixtures(project(":miru-adapters")))
    testImplementation(testFixtures(project(":miru-api")))
    testImplementation(testFixtures(project(":miru-persistence")))
    testImplementation(libs.konsist)
    testImplementation(libs.snakeyaml.engine.kmp)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.websockets)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
}

application {
    mainClass.set("app.hononeko.miru.ApplicationKt")
}

// Trim unused transitive leaf artifacts from the packaged fat JAR and verify app tests pass without them.
// Keep ktor-openapi-schema, ktor-server-routing-openapi (required by ContentNegotiation/KotlinxSerializationConverter),
// okio (required by ktor-client-okhttp), netty-transport-classes-epoll/kqueue, netty-codec-http2,
// com.typesafe:config, and kotlin-reflect.
configurations.matching { it.name == "runtimeClasspath" || it.name == "testRuntimeClasspath" }.configureEach {
    // Unused Ktor OpenAPI leaf transitives (pulled in by ktor-server-content-negotiation & ktor-serialization-kotlinx)
    exclude(group = "io.ktor", module = "ktor-server-auth")
    exclude(group = "io.ktor", module = "ktor-server-auth-api-key")
    exclude(group = "io.ktor", module = "ktor-server-csrf")
    exclude(group = "io.ktor", module = "ktor-server-sessions")
    exclude(group = "com.charleskorn.kaml", module = "kaml")
    // Unused Netty codecs & legacy ALPN API (Miru serves HTTP/1.1 & HTTP/2 only on JDK 25)
    exclude(group = "io.netty", module = "netty-codec-native-quic")
    exclude(group = "io.netty", module = "netty-codec-http3")
    exclude(group = "io.netty", module = "netty-codec-classes-quic")
    exclude(group = "io.netty", module = "netty-codec-protobuf")
    exclude(group = "io.netty", module = "netty-codec-marshalling")
    exclude(group = "org.eclipse.jetty.alpn", module = "alpn-api")
    // Unused Flyway database module and compile-only PostgreSQL annotations
    exclude(group = "org.flywaydb", module = "flyway-database-cockroachdb")
    exclude(group = "org.checkerframework", module = "checker-qual")
}

// Keep snakeyaml-engine-kmp (and its urlencoder-lib transitive) out of the production fat JAR;
// they are used only by OpenApiRouteParityTest on testRuntimeClasspath.
configurations.named("runtimeClasspath").configure {
    exclude(group = "it.krzeminski", module = "snakeyaml-engine-kmp")
    exclude(group = "net.thauvin.erik.urlencoder", module = "urlencoder-lib")
}

tasks.named<Test>("test") {
    // Checked for JSON parity and valid miru_* metrics by MiruMetricsServiceTest
    inputs.file(rootProject.layout.projectDirectory.file("docs/grafana/miru-dashboard.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("charts/miru/files/miru-dashboard.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    // Checked for module dependency boundaries by ArchitectureBoundaryTest
    inputs.file(rootProject.layout.projectDirectory.file("miru-runtime/build.gradle.kts")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("miru-services/build.gradle.kts")).withPathSensitivity(PathSensitivity.RELATIVE)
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

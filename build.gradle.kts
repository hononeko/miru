plugins {
    base
    id("miru.kotlin-conventions") apply false
    alias(libs.plugins.kover)
}

group = "app.hononeko.miru"
version =
    providers
        .gradleProperty("version")
        .orNull
        ?.takeIf { it != "unspecified" && it.isNotBlank() }
        ?: "1.0.0"

repositories {
    maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
    mavenCentral()
}

dependencies {
    kover(project(":miru-core"))
    kover(project(":miru-analytics"))
    kover(project(":miru-persistence"))
    kover(project(":miru-api"))
    kover(project(":miru-app"))
}

tasks.named("check") {
    dependsOn(
        ":miru-core:check",
        ":miru-analytics:check",
        ":miru-persistence:check",
        ":miru-api:check",
        ":miru-app:check",
        "koverXmlReport",
    )
}

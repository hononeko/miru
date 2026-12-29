import kotlinx.kover.gradle.plugin.dsl.CoverageUnit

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
    kover(project(":miru-runtime"))
    kover(project(":miru-services"))
    kover(project(":miru-auth"))
    kover(project(":miru-analytics"))
    kover(project(":miru-persistence"))
    kover(project(":miru-adapters"))
    kover(project(":miru-importers"))
    kover(project(":miru-api"))
    kover(project(":miru-app"))
}

kover {
    reports {
        filters {
            excludes {
                // Exclude pure @Serializable DTO/model classes whose compiler-generated
                // write$Self / SerializationConstructorMarker bitmasks inflate missed branches.
                annotatedBy("kotlinx.serialization.Serializable")
            }
        }
        verify {
            rule("Minimum backend branch coverage") {
                minBound(70, CoverageUnit.BRANCH)
            }
        }
    }
}

tasks.named("check") {
    dependsOn(
        ":miru-core:check",
        ":miru-runtime:check",
        ":miru-services:check",
        ":miru-auth:check",
        ":miru-analytics:check",
        ":miru-persistence:check",
        ":miru-adapters:check",
        ":miru-importers:check",
        ":miru-api:check",
        ":miru-app:check",
        "koverXmlReport",
    )
}

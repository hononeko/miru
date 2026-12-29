pluginManagement {
    includeBuild("build-logic")
    repositories {
        // Google's mirror of Maven Central first: Central rate-limits CI runners (HTTP 429), and Gradle moves to the
        // next repository only when one answers "not found", never on an error. Whatever the mirror lacks (plugins
        // published only to the portal, releases it has not copied yet) answers "not found" there and comes from below.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "miru"

include(
    ":miru-core",
    ":miru-runtime",
    ":miru-services",
    ":miru-auth",
    ":miru-analytics",
    ":miru-persistence",
    ":miru-adapters",
    ":miru-importers",
    ":miru-api",
    ":miru-app",
)

// CI isolates the local build cache outside ~/.gradle/caches so gradle/actions/setup-gradle
// (which caches ~/.gradle/caches) does not duplicate or overwrite it with stale task outputs.
providers
    .environmentVariable("MIRU_GRADLE_BUILD_CACHE_DIR")
    .orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { cacheDir ->
        buildCache {
            local {
                directory = file(cacheDir)
            }
        }
    }

import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("dev.detekt")
    id("org.jetbrains.kotlinx.kover")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

group = "app.hononeko.miru"
version =
    providers
        .gradleProperty("version")
        .orNull
        ?.takeIf { it != "unspecified" && it.isNotBlank() }
        ?: "1.0.0"

repositories {
    // Google's mirror of Maven Central first: Central rate-limits CI runners (HTTP 429), and Gradle moves to the next
    // repository only when one answers "not found", never on an error. Releases the mirror has not copied yet answer
    // "not found" there and come from Central.
    maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
    mavenCentral()
}

dependencies {
    testImplementation(libs.findBundle("kotest").get())
    testImplementation(libs.findLibrary("mockk").get())
    testImplementation(libs.findLibrary("kotlinx-coroutines-test").get())
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        allWarningsAsErrors.set(true)
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
        )
    }
}

val repoRootDir = rootProject.projectDir

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    workingDir = repoRootDir
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

val testTask =
    tasks.named<Test>("test") {
        // Short-lived Kover-instrumented test forks spend significant CPU in C2 JIT warmup; C1-only
        // tiered compilation cuts unit-test wall time without affecting integrationTest benchmarks.
        jvmArgs("-XX:+TieredCompilation", "-XX:TieredStopAtLevel=1")
        maxParallelForks =
            if (System.getenv("CI").equals("true", ignoreCase = true)) {
                Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            } else {
                (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
            }
        filter {
            excludeTestsMatching("*IntegrationTest")
            excludeTestsMatching("*IT")
            isFailOnNoMatchingTests = false
        }
    }

tasks.register<Test>("integrationTest") {
    description = "Runs integration tests (e.g. Testcontainers)."
    group = "verification"
    testClassesDirs = testTask.get().testClassesDirs
    classpath = testTask.get().classpath
    filter {
        includeTestsMatching("*IntegrationTest")
        includeTestsMatching("*IT")
        isFailOnNoMatchingTests = false
    }
    shouldRunAfter(testTask)
}

tasks.named<org.gradle.jvm.tasks.Jar>("jar") {
    manifest {
        attributes["Implementation-Version"] = project.version.toString()
    }
}

// Everything `shadowJar` resolves: the libraries, plus the Kotlin compiler and its serialization plugin.
val shadowJarBuildClasspaths =
    setOf(
        "compileClasspath",
        "runtimeClasspath",
        "annotationProcessor",
        "kotlinCompilerClasspath",
        "kotlinCompilerPluginClasspathMain",
        "kotlinBuildToolsApiClasspath",
    )

// The Docker build runs this with only the build scripts copied in, so the downloaded jars live in a layer that only
// changes with the build scripts, and a source-only change builds the image without downloading anything.
tasks.register("downloadDependencies") {
    description = "Downloads external dependencies shadowJar needs, without compiling anything."
    val externalFiles = objects.fileCollection()
    configurations.matching { it.name in shadowJarBuildClasspaths }.configureEach {
        externalFiles.from(
            incoming
                .artifactView {
                    componentFilter { it !is ProjectComponentIdentifier }
                }.files,
        )
    }
    doLast {
        logger.lifecycle("Downloaded {} external dependency files", externalFiles.files.size)
    }
}

detekt {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom(rootProject.layout.projectDirectory.file("config/detekt/detekt.yml"))
}

kover {
    currentProject {
        sources {
            excludedSourceSets.add("testFixtures")
        }
        instrumentation {
            disabledForTestTasks.add("integrationTest")
        }
    }
    reports {
        filters {
            excludes {
                annotatedBy("kotlinx.serialization.Serializable")
            }
        }
    }
}

tasks.named("detekt") {
    enabled = false
}

tasks.named("check") {
    dependsOn("detektMain", "detektTest")
}

plugins.withId("java-test-fixtures") {
    tasks.named("detektTest") {
        dependsOn("detektTestFixtures")
    }
}

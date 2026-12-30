package app.hononeko.miru

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

private const val ROOT_PKG = "app.hononeko.miru"
private const val MAX_PRODUCTION_FILE_LINES = 1_200

/**
 * Frozen ratchet for pre-existing production Kotlin files exceeding [MAX_PRODUCTION_FILE_LINES].
 * New production files must stay at or below [MAX_PRODUCTION_FILE_LINES] LOC; existing entries may
 * never grow past their ceiling and must be removed once refactored below [MAX_PRODUCTION_FILE_LINES].
 */
private val LEGACY_LARGE_PRODUCTION_FILE_CEILINGS: Map<String, Int> =
    mapOf(
        "miru-persistence/MediaGraphStore.kt" to 1_629,
        "miru-runtime/LibraryStatsCollector.kt" to 1_471,
        "miru-analytics/LibraryQueryService.kt" to 1_441,
        "miru-adapters/SiloMediaServerAdapter.kt" to 1_432,
        "miru-runtime/ServerInstanceRuntime.kt" to 1_278,
        "miru-persistence/HistoryDimensionStore.kt" to 1_377,
        "miru-persistence/ExposedHistoryMediaQueries.kt" to 1_337,
        "miru-adapters/PlexMediaServerAdapter.kt" to 1_273,
        "miru-persistence/MediaGraphQueries.kt" to 1_254,
        "miru-analytics/StatsOverviewService.kt" to 1_241,
        "miru-persistence/ExposedAnalyticsQueryRepository.kt" to 1_216,
    )

/**
 * Split-package ratchet: all 10 Gradle modules own disjoint package roots (`emptyMap()`).
 * No production package may span multiple Gradle modules.
 */
private val ALLOWED_SPLIT_PACKAGES: Map<String, Set<String>> = emptyMap()

private val BLOCK_COMMENT_REGEX = Regex("""/\*.*?\*/""", setOf(RegexOption.DOT_MATCHES_ALL))
private val TRIPLE_QUOTED_STRING_REGEX = Regex("""["]{3}[\s\S]*?["]{3}""")
private val DOUBLE_QUOTED_STRING_REGEX = Regex(""""(?:\\.|[^"\\])*"""")
private val RUN_CATCHING_CALL_REGEX = Regex("""\brunCatching\b""")
private val EXIT_PROCESS_CALL_REGEX = Regex("""\bexitProcess\s*\(""")
private val WEAK_DIGEST_REGEX =
    Regex("""MessageDigest\s*\.\s*getInstance\s*\(\s*"(?:MD2|MD5|SHA|SHA-1|SHA1)"\s*\)""", RegexOption.IGNORE_CASE)
private val NON_TEST_PERSISTENCE_PROJECT_DEP_REGEX =
    Regex("""\b(?:implementation|api|compileOnly|runtimeOnly)\s*\(\s*project\s*\(\s*":miru-persistence"\s*\)\s*\)""")
private val ANY_IMPORTERS_PROJECT_DEP_REGEX =
    Regex("""project\s*\(\s*":miru-importers"\s*\)""")

private fun countLines(text: String): Int {
    if (text.isEmpty()) return 0
    val normalized = text.removeSuffix("\n").removeSuffix("\r")
    return normalized.count { it == '\n' } + 1
}

private fun readRepoBuildScript(relativePath: String): String {
    val direct = Path.of(relativePath)
    val resolved = if (Files.isRegularFile(direct)) direct else Path.of("..", relativePath)
    require(Files.isRegularFile(resolved)) { "Expected Gradle build script at '$relativePath'" }
    return stripComments(Files.readString(resolved))
}

private fun stripComments(source: String): String =
    BLOCK_COMMENT_REGEX
        .replace(source, " ")
        .lineSequence()
        .map { line ->
            val commentIdx = line.indexOf("//")
            if (commentIdx >= 0) line.substring(0, commentIdx) else line
        }.joinToString("\n")

private fun stripCommentsAndStrings(source: String): String {
    val noBlockComments = BLOCK_COMMENT_REGEX.replace(source, " ")
    val noTripleStrings = TRIPLE_QUOTED_STRING_REGEX.replace(noBlockComments, " ")
    return noTripleStrings
        .lineSequence()
        .map { line ->
            val noDoubleStrings = DOUBLE_QUOTED_STRING_REGEX.replace(line, " ")
            val commentIdx = noDoubleStrings.indexOf("//")
            if (commentIdx >= 0) noDoubleStrings.substring(0, commentIdx) else noDoubleStrings
        }.joinToString("\n")
}

/**
 * Hexagonal architecture boundary tests locking Miru's package dependency DAG, module boundaries,
 * coroutine/Arrow safety invariants, and zero split packages across all 10 Gradle subprojects.
 */
class ArchitectureBoundaryTest :
    FunSpec({
        val productionScope = Konsist.scopeFromProduction()
        val productionFiles: List<KoFileDeclaration> = productionScope.files

        val adapterSubpackages: List<String> =
            productionFiles
                .mapNotNull { it.packagee?.name }
                .filter { it.startsWith("$ROOT_PKG.adapter.") }
                .map { pkg -> "$ROOT_PKG.adapter.${pkg.removePrefix("$ROOT_PKG.adapter.").substringBefore('.')}" }
                .distinct()
                .sorted()

        val providerAdapterPackages: List<String> =
            adapterSubpackages.filterNot {
                it in setOf("$ROOT_PKG.adapter.http", "$ROOT_PKG.adapter.runtime", "$ROOT_PKG.adapter.providers")
            }

        val concreteProviderAdapterPackages: List<String> =
            providerAdapterPackages.filterNot { it == "$ROOT_PKG.adapter.subsonic" }

        val integrationSubpackages: List<String> =
            productionFiles
                .mapNotNull { it.packagee?.name }
                .filter { it.startsWith("$ROOT_PKG.integration.") }
                .map { pkg -> "$ROOT_PKG.integration.${pkg.removePrefix("$ROOT_PKG.integration.").substringBefore('.')}" }
                .distinct()
                .sorted()

        fun filesInPackageOrSubpackages(basePackage: String): List<KoFileDeclaration> =
            productionFiles.filter { file ->
                val pkg = file.packagee?.name ?: return@filter false
                pkg == basePackage || pkg.startsWith("$basePackage.")
            }

        fun filesInExactPackage(exactPackage: String): List<KoFileDeclaration> =
            productionFiles.filter { it.packagee?.name == exactPackage }

        fun matchesPrefix(
            importName: String,
            prefix: String,
        ): Boolean = importName == prefix || importName.startsWith("$prefix.")

        fun assertNoForbiddenImports(
            scopeLabel: String,
            files: List<KoFileDeclaration>,
            forbiddenPrefixes: List<String>,
            ignoreImport: (KoFileDeclaration, String) -> Boolean = { _, _ -> false },
        ) {
            withClue("$scopeLabel must contain at least one production file") {
                files.shouldNotBeEmpty()
            }
            val violations =
                files.flatMap { file ->
                    val badImports =
                        file.imports
                            .map { it.name }
                            .filterNot { importName -> ignoreImport(file, importName) }
                            .filter { importName -> forbiddenPrefixes.any { prefix -> matchesPrefix(importName, prefix) } }
                    badImports.map { importName -> "${file.nameWithExtension} (${file.packagee?.name}) -> $importName" }
                }
            withClue("Forbidden imports in $scopeLabel:\n${violations.joinToString("\n")}") {
                violations.shouldBeEmpty()
            }
        }

        fun assertNoForbiddenFqns(
            scopeLabel: String,
            files: List<KoFileDeclaration>,
            forbiddenPrefixes: List<String>,
            ignoreFqn: (KoFileDeclaration, String) -> Boolean = { _, _ -> false },
        ) {
            if (forbiddenPrefixes.isEmpty()) return
            val escapedPrefixes =
                forbiddenPrefixes
                    .distinct()
                    .sortedByDescending { it.length }
                    .joinToString("|") { Regex.escape(it) }
            val fqnRegex = Regex("""(?<![A-Za-z0-9_.])(?:$escapedPrefixes)(?:\.[A-Za-z0-9_]+)*""")
            val violations =
                files.flatMap { file ->
                    val pkg = file.packagee?.name.orEmpty()
                    val codeOnly =
                        stripCommentsAndStrings(file.text)
                            .lineSequence()
                            .filterNot { line ->
                                val trimmed = line.trimStart()
                                trimmed.startsWith("package ") || trimmed.startsWith("import ")
                            }.joinToString("\n")
                    fqnRegex
                        .findAll(codeOnly)
                        .map { it.value }
                        .filterNot { it == pkg }
                        .filterNot { fqn -> ignoreFqn(file, fqn) }
                        .filter { fqn -> forbiddenPrefixes.any { prefix -> matchesPrefix(fqn, prefix) } }
                        .distinct()
                        .map { fqn -> "${file.nameWithExtension} ($pkg) -> FQN $fqn" }
                        .toList()
                }
            withClue("Forbidden fully-qualified references in $scopeLabel:\n${violations.joinToString("\n")}") {
                violations.shouldBeEmpty()
            }
        }

        test("dynamic adapter provider discovery finds concrete media providers without hardcoding") {
            providerAdapterPackages.shouldNotBeEmpty()
            concreteProviderAdapterPackages.shouldNotBeEmpty()
            withClue("Shared infrastructure subpackages must not be classified as provider adapters") {
                providerAdapterPackages.none {
                    it in setOf("$ROOT_PKG.adapter.http", "$ROOT_PKG.adapter.runtime", "$ROOT_PKG.adapter.providers")
                } shouldBe true
            }
        }

        test("domain.. has zero framework, adapter, persistence, HTTP, analytics, or importer imports") {
            val files = filesInPackageOrSubpackages("$ROOT_PKG.domain")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.adapter",
                    "$ROOT_PKG.persistence",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.integration",
                )
            assertNoForbiddenImports("domain..", files, forbidden)
            assertNoForbiddenFqns("domain..", files, forbidden)
        }

        test("adapter root contracts have zero Ktor, Exposed, persistence repo, HTTP, analytics, runtime, or concrete provider imports") {
            val files = filesInExactPackage("$ROOT_PKG.adapter")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.importer",
                ) + adapterSubpackages
            assertNoForbiddenImports("adapter (pure contracts)", files, forbidden)
            assertNoForbiddenFqns("adapter (pure contracts)", files, forbidden)
        }

        test("session.. and library.. have zero Ktor, Exposed, SQL, HTTP, analytics, importer, or concrete provider imports") {
            val files =
                filesInPackageOrSubpackages("$ROOT_PKG.session") +
                    filesInPackageOrSubpackages("$ROOT_PKG.library")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.importer",
                ) + providerAdapterPackages
            assertNoForbiddenImports("session.. & library..", files, forbidden)
            assertNoForbiddenFqns("session.. & library..", files, forbidden)
        }

        test("concrete media adapters and shared subsonic core stay isolated from each other and upper layers") {
            val sharedForbidden =
                listOf(
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.importer",
                )
            concreteProviderAdapterPackages.forEach { providerPkg ->
                val files = filesInPackageOrSubpackages(providerPkg)
                val siblings = concreteProviderAdapterPackages.filterNot { it == providerPkg }
                val forbidden = sharedForbidden + siblings
                assertNoForbiddenImports("$providerPkg..", files, forbidden)
                assertNoForbiddenFqns("$providerPkg..", files, forbidden)
            }

            val subsonicFiles = filesInPackageOrSubpackages("$ROOT_PKG.adapter.subsonic")
            val subsonicForbidden = sharedForbidden + concreteProviderAdapterPackages
            assertNoForbiddenImports("adapter.subsonic..", subsonicFiles, subsonicForbidden)
            assertNoForbiddenFqns("adapter.subsonic..", subsonicFiles, subsonicForbidden)
        }

        test("importer.core.. is source-agnostic and Tautulli/Tracearr/Server importers do not cross-import") {
            val portFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.port")
            withClue("importer.port.. must live strictly in :miru-core") {
                portFiles.shouldNotBeEmpty()
                portFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-core")
            }
            val portForbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.persistence.exposed",
                    "$ROOT_PKG.runtime",
                ) + providerAdapterPackages
            assertNoForbiddenImports("importer.port..", portFiles, portForbidden)
            assertNoForbiddenFqns("importer.port..", portFiles, portForbidden)
            assertNoForbiddenImports(
                scopeLabel = "importer.port.. -> concrete importers",
                files = portFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp -> matchesPrefix(imp, "$ROOT_PKG.importer.port") },
            )

            val coreFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.core")
            assertNoForbiddenImports(
                scopeLabel = "importer.core..",
                files = coreFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port")
                },
            )

            val pureImporterCoreFiles =
                coreFiles.filter { file ->
                    file.nameWithExtension in
                        setOf(
                            "CanonicalImportModels.kt",
                            "CanonicalImportNdjson.kt",
                            "CanonicalHistoryImportPort.kt",
                            "DuplicateClusterer.kt",
                            "ImportPlayNormalizer.kt",
                            "SemanticDeduplicator.kt",
                        )
                }
            val pureImporterCoreForbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                ) + providerAdapterPackages
            assertNoForbiddenImports("pure importer.core..", pureImporterCoreFiles, pureImporterCoreForbidden)
            assertNoForbiddenFqns("pure importer.core..", pureImporterCoreFiles, pureImporterCoreForbidden)

            val tautulliFiles = filesInExactPackage("$ROOT_PKG.importer")
            assertNoForbiddenImports(
                scopeLabel = "importer (Tautulli)",
                files = tautulliFiles,
                forbiddenPrefixes =
                    listOf(
                        "$ROOT_PKG.importer.jellystat",
                        "$ROOT_PKG.importer.tracearr",
                        "$ROOT_PKG.importer.streamystats",
                        "$ROOT_PKG.importer.server",
                        "$ROOT_PKG.importer.reconcile",
                        "$ROOT_PKG.importer.cli",
                    ),
            )

            val tracearrFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.tracearr")
            assertNoForbiddenImports(
                scopeLabel = "importer.tracearr..",
                files = tracearrFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.tracearr")
                },
            )

            val jellystatFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.jellystat")
            assertNoForbiddenImports(
                scopeLabel = "importer.jellystat..",
                files = jellystatFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.jellystat")
                },
            )

            val streamystatsFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.streamystats")
            assertNoForbiddenImports(
                scopeLabel = "importer.streamystats..",
                files = streamystatsFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.streamystats")
                },
            )

            val serverImporterFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.server")
            assertNoForbiddenImports(
                scopeLabel = "importer.server..",
                files = serverImporterFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.server")
                },
            )
        }

        test("canonical import DTOs/port and source-specific importers enforce ACL isolation from persistence and analytics") {
            val canonicalContractFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.importer.core").filter { file ->
                    file.nameWithExtension in
                        setOf(
                            "CanonicalImportModels.kt",
                            "CanonicalImportNdjson.kt",
                            "CanonicalHistoryImportPort.kt",
                            "SemanticDeduplicator.kt",
                        )
                }
            assertNoForbiddenImports(
                scopeLabel = "canonical import DTOs, semantic dedup & inbound port",
                files = canonicalContractFiles,
                forbiddenPrefixes =
                    listOf(
                        "io.ktor",
                        "org.jetbrains.exposed",
                        "java.sql",
                        "$ROOT_PKG.persistence",
                        "$ROOT_PKG.analytics",
                    ) + providerAdapterPackages,
            )

            val sourceImporterFiles =
                filesInExactPackage("$ROOT_PKG.importer") +
                    filesInPackageOrSubpackages("$ROOT_PKG.importer.jellystat") +
                    filesInPackageOrSubpackages("$ROOT_PKG.importer.tracearr") +
                    filesInPackageOrSubpackages("$ROOT_PKG.importer.playbackreporting") +
                    filesInPackageOrSubpackages("$ROOT_PKG.importer.streamystats")
            val forbiddenForSourceImporters =
                listOf(
                    "$ROOT_PKG.persistence.model",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.session",
                )
            assertNoForbiddenImports(
                "Tautulli, Jellystat, Tracearr & PlaybackReporting importers (ACL)",
                sourceImporterFiles,
                forbiddenForSourceImporters,
            )
            assertNoForbiddenFqns(
                "Tautulli, Jellystat, Tracearr & PlaybackReporting importers (ACL)",
                sourceImporterFiles,
                forbiddenForSourceImporters,
            )
        }

        test("persistence.model.. has zero Exposed, Ktor, HTTP, outbound webhook, service, or analytics imports") {
            val files = filesInPackageOrSubpackages("$ROOT_PKG.persistence.model")
            val forbidden =
                listOf(
                    "org.jetbrains.exposed",
                    "io.ktor",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.analytics",
                )
            assertNoForbiddenImports(
                scopeLabel = "persistence.model..",
                files = files,
                forbiddenPrefixes = forbidden,
                ignoreImport = { _, imp -> matchesPrefix(imp, "$ROOT_PKG.webhook.inbound") },
            )
            assertNoForbiddenFqns(
                scopeLabel = "persistence.model..",
                files = files,
                forbiddenPrefixes = forbidden,
                ignoreFqn = { _, fqn -> matchesPrefix(fqn, "$ROOT_PKG.webhook.inbound") },
            )
        }

        test("persistence.repository.. has zero analytics.service, HTTP, or concrete media-server adapter imports") {
            val files = filesInPackageOrSubpackages("$ROOT_PKG.persistence.repository")
            val forbidden =
                listOf(
                    "$ROOT_PKG.analytics.service",
                    "$ROOT_PKG.http",
                ) + providerAdapterPackages
            assertNoForbiddenImports("persistence.repository..", files, forbidden)
            assertNoForbiddenFqns("persistence.repository..", files, forbidden)
        }

        test("analytics.rollup.. contains only pure rollup calculations with zero Exposed, SQL, Ktor, or persistence imports") {
            val files = filesInPackageOrSubpackages("$ROOT_PKG.analytics.rollup")
            val forbidden =
                listOf(
                    "org.jetbrains.exposed",
                    "java.sql",
                    "io.ktor",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics.http",
                ) + providerAdapterPackages
            assertNoForbiddenImports("analytics.rollup..", files, forbidden)
            assertNoForbiddenFqns("analytics.rollup..", files, forbidden)
        }

        test("analytics.patterns.. and analytics.service.. have zero Exposed, SQL, table/rollup, or concrete provider imports") {
            val files =
                filesInPackageOrSubpackages("$ROOT_PKG.analytics.patterns") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.service")
            val forbidden =
                listOf(
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                ) + providerAdapterPackages
            assertNoForbiddenImports("analytics.patterns.. & analytics.service..", files, forbidden)
            assertNoForbiddenFqns("analytics.patterns.. & analytics.service..", files, forbidden)
        }

        test("CQRS read-only analytics and read services never import PlaybackWriteRepository or composite PlaybackHistoryRepository") {
            val forbiddenWriteAndCompositePorts =
                listOf(
                    "$ROOT_PKG.persistence.repository.PlaybackWriteRepository",
                    "$ROOT_PKG.persistence.exposed.ExposedPlaybackWriteRepository",
                    "$ROOT_PKG.persistence.repository.PlaybackHistoryRepository",
                    "$ROOT_PKG.persistence.exposed.ExposedPlaybackHistoryRepository",
                )
            val analyticsReadFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.analytics.service") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.patterns") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.http")
            assertNoForbiddenImports(
                "analytics (service/patterns/http) CQRS read-only boundary",
                analyticsReadFiles,
                forbiddenWriteAndCompositePorts,
            )
            assertNoForbiddenFqns(
                "analytics (service/patterns/http) CQRS read-only boundary",
                analyticsReadFiles,
                forbiddenWriteAndCompositePorts,
            )

            val readOnlyServiceFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.service").filter { file ->
                    file.nameWithExtension in
                        setOf(
                            "StreamsAndUsersService.kt",
                            "MediaDetailsService.kt",
                            "MediaDetailsQueryService.kt",
                            "MediaChildrenService.kt",
                            "MediaGuidResolveService.kt",
                            "MediaItemStatsService.kt",
                            "TautulliCompatService.kt",
                        )
                }
            assertNoForbiddenImports(
                "read-only services (StreamsAndUsers/MediaDetails/TautulliCompat) CQRS boundary",
                readOnlyServiceFiles,
                forbiddenWriteAndCompositePorts,
            )
            assertNoForbiddenFqns(
                "read-only services (StreamsAndUsers/MediaDetails/TautulliCompat) CQRS boundary",
                readOnlyServiceFiles,
                forbiddenWriteAndCompositePorts,
            )

            val historyReadRepoFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.persistence.repository").filter { file ->
                    file.nameWithExtension == "HistoryReadRepository.kt"
                }
            assertNoForbiddenImports(
                "HistoryReadRepository CQRS read-only isolation",
                historyReadRepoFiles,
                listOf(
                    "$ROOT_PKG.persistence.repository.PlaybackWriteRepository",
                    "$ROOT_PKG.persistence.exposed.ExposedPlaybackWriteRepository",
                    "$ROOT_PKG.persistence.exposedQuery",
                ),
            )
        }

        test("auth.. has zero Ktor, HTTP DTO/route, persistence internal, adapter, backup, or importer dependencies") {
            val authFiles = filesInPackageOrSubpackages("$ROOT_PKG.auth")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.persistence.exposed",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.backup",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.scheduler",
                    "$ROOT_PKG.leadership",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.adapter.runtime",
                    "$ROOT_PKG.webhook.delivery",
                    "$ROOT_PKG.webhook.WebhookRail",
                ) + providerAdapterPackages
            assertNoForbiddenImports("auth..", authFiles, forbidden)
            assertNoForbiddenFqns("auth..", authFiles, forbidden)

            val coreAuthFiles = authFiles.filter { it.moduleName == "miru-core" }
            val coreAuthForbidden =
                listOf(
                    "io.ktor",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.service",
                )
            assertNoForbiddenImports("miru-core auth..", coreAuthFiles, coreAuthForbidden)
            assertNoForbiddenFqns("miru-core auth..", coreAuthFiles, coreAuthForbidden)
        }

        test("webhook.. isolates persistence internals, HTTP server, analytics, backup, importers, and media providers") {
            val webhookFiles = filesInPackageOrSubpackages("$ROOT_PKG.webhook")
            val forbidden =
                listOf(
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "io.ktor.server",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.backup",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.scheduler",
                    "$ROOT_PKG.leadership",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.adapter.runtime",
                ) + providerAdapterPackages
            assertNoForbiddenImports("webhook..", webhookFiles, forbidden)
            assertNoForbiddenFqns("webhook..", webhookFiles, forbidden)

            val coreWebhookFiles = webhookFiles.filter { it.moduleName == "miru-core" }
            assertNoForbiddenImports("miru-core webhook..", coreWebhookFiles, listOf("io.ktor"))
            assertNoForbiddenFqns("miru-core webhook..", coreWebhookFiles, listOf("io.ktor"))
        }

        test("inbound webhook subsystem enforces ADR-006 hexagonal boundaries across core, runtime, persistence, and api") {
            val inboundCoreFiles = filesInExactPackage("$ROOT_PKG.webhook.inbound")
            withClue("webhook.inbound contracts must live strictly in :miru-core") {
                inboundCoreFiles.shouldNotBeEmpty()
                inboundCoreFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-core")
            }
            val inboundCoreForbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.persistence",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.integration",
                ) + providerAdapterPackages
            assertNoForbiddenImports("webhook.inbound (ADR-006 :miru-core SPI)", inboundCoreFiles, inboundCoreForbidden)
            assertNoForbiddenFqns("webhook.inbound (ADR-006 :miru-core SPI)", inboundCoreFiles, inboundCoreForbidden)

            val inboundEngineFiles = filesInPackageOrSubpackages("$ROOT_PKG.webhook.inbound.engine")
            withClue("webhook.inbound.engine.. must live strictly in :miru-runtime") {
                inboundEngineFiles.shouldNotBeEmpty()
                inboundEngineFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-runtime")
            }
            val inboundEngineForbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.persistence",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.integration",
                ) + providerAdapterPackages
            assertNoForbiddenImports("webhook.inbound.engine.. (ADR-006 :miru-runtime)", inboundEngineFiles, inboundEngineForbidden)
            assertNoForbiddenFqns("webhook.inbound.engine.. (ADR-006 :miru-runtime)", inboundEngineFiles, inboundEngineForbidden)

            val inboundApiFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.http").filter {
                    it.nameWithExtension == "InboundWebhookRoutes.kt" ||
                        it.nameWithExtension == "InboundWebhookAuthPlugin.kt"
                }
            withClue("InboundWebhookRoutes.kt and InboundWebhookAuthPlugin.kt must be audited under :miru-api") {
                inboundApiFiles.map { it.nameWithExtension }.toSet() shouldBe
                    setOf("InboundWebhookRoutes.kt", "InboundWebhookAuthPlugin.kt")
            }
            val inboundRoutesForbidden =
                listOf(
                    "$ROOT_PKG.persistence.repository.InboundWebhookRepository",
                    "$ROOT_PKG.webhook.inbound.engine.InboundTriggerCoordinator",
                    "$ROOT_PKG.persistence.webhook.PostgresTriggerRelayBus",
                    "$ROOT_PKG.integration",
                ) + providerAdapterPackages
            assertNoForbiddenImports("http/InboundWebhook* (ADR-006 :miru-api)", inboundApiFiles, inboundRoutesForbidden)
            assertNoForbiddenFqns("http/InboundWebhook* (ADR-006 :miru-api)", inboundApiFiles, inboundRoutesForbidden)

            val inboundServiceFiles =
                filesInExactPackage("$ROOT_PKG.service").filter {
                    it.nameWithExtension.startsWith("InboundWebhook") ||
                        it.nameWithExtension == "GenericInboundWebhookClassifier.kt"
                }
            withClue("Inbound webhook service files must live in :miru-services") {
                inboundServiceFiles.shouldNotBeEmpty()
                inboundServiceFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-services")
            }
            val inboundServiceForbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.integration",
                ) + providerAdapterPackages
            assertNoForbiddenImports("service/InboundWebhook* (ADR-006 :miru-services)", inboundServiceFiles, inboundServiceForbidden)
            assertNoForbiddenFqns("service/InboundWebhook* (ADR-006 :miru-services)", inboundServiceFiles, inboundServiceForbidden)

            val persistenceWebhookFiles = filesInPackageOrSubpackages("$ROOT_PKG.persistence.webhook")
            withClue("persistence.webhook.. must live strictly in :miru-persistence") {
                persistenceWebhookFiles.shouldNotBeEmpty()
                persistenceWebhookFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-persistence")
            }
            val persistenceWebhookForbidden =
                listOf(
                    "io.ktor",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.integration",
                ) + providerAdapterPackages
            assertNoForbiddenImports(
                "persistence.webhook.. (ADR-006 :miru-persistence)",
                persistenceWebhookFiles,
                persistenceWebhookForbidden,
            )
            assertNoForbiddenFqns(
                "persistence.webhook.. (ADR-006 :miru-persistence)",
                persistenceWebhookFiles,
                persistenceWebhookForbidden,
            )
        }

        test("backup.. stays isolated from Ktor, Exposed, SQL, repositories, HTTP, analytics, services, and adapters") {
            val backupFiles = filesInPackageOrSubpackages("$ROOT_PKG.backup")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.leadership",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.adapter",
                )
            assertNoForbiddenImports("backup..", backupFiles, forbidden)
            assertNoForbiddenFqns("backup..", backupFiles, forbidden)
        }

        test("artwork.. isolates persistence internals, HTTP server, analytics, webhooks, backup, and concrete providers") {
            val artworkFiles = filesInPackageOrSubpackages("$ROOT_PKG.artwork")
            val forbidden =
                listOf(
                    "io.ktor.server",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.backup",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.scheduler",
                    "$ROOT_PKG.leadership",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.adapter.runtime",
                ) + providerAdapterPackages
            assertNoForbiddenImports("artwork..", artworkFiles, forbidden)
            assertNoForbiddenFqns("artwork..", artworkFiles, forbidden)

            val coreArtworkFiles = artworkFiles.filter { it.moduleName == "miru-core" }
            val coreArtworkForbidden =
                listOf(
                    "io.ktor",
                    "java.lang.foreign",
                    "java.nio.file.attribute.PosixFilePermissions",
                    "$ROOT_PKG.adapter",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.persistence.repository",
                )
            assertNoForbiddenImports("miru-core artwork..", coreArtworkFiles, coreArtworkForbidden)
            assertNoForbiddenFqns("miru-core artwork..", coreArtworkFiles, coreArtworkForbidden)
        }

        test("scheduler.. isolates Ktor, Exposed, SQL, HTTP, analytics, importers, and concrete media/integration adapters") {
            val schedulerFiles = filesInPackageOrSubpackages("$ROOT_PKG.scheduler")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.leadership",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.runtime",
                ) + providerAdapterPackages + integrationSubpackages
            assertNoForbiddenImports("scheduler..", schedulerFiles, forbidden)
            assertNoForbiddenFqns("scheduler..", schedulerFiles, forbidden)

            val coreSchedulerFiles = schedulerFiles.filter { it.moduleName == "miru-core" }
            val coreSchedulerForbidden =
                listOf(
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.backup",
                    "$ROOT_PKG.auth",
                    "$ROOT_PKG.config",
                )
            assertNoForbiddenImports("miru-core scheduler..", coreSchedulerFiles, coreSchedulerForbidden)
            assertNoForbiddenFqns("miru-core scheduler..", coreSchedulerFiles, coreSchedulerForbidden)
        }

        test("leadership.. keeps JDBC strictly inside :miru-persistence and stays isolated from application subsystems") {
            val leadershipFiles = filesInPackageOrSubpackages("$ROOT_PKG.leadership")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.adapter",
                    "$ROOT_PKG.auth",
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.backup",
                    "$ROOT_PKG.artwork",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.scheduler",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.runtime",
                )
            assertNoForbiddenImports("leadership..", leadershipFiles, forbidden)
            assertNoForbiddenFqns("leadership..", leadershipFiles, forbidden)

            val nonPersistenceLeadershipFiles = leadershipFiles.filter { it.moduleName != "miru-persistence" }
            assertNoForbiddenImports("non-persistence leadership..", nonPersistenceLeadershipFiles, listOf("java.sql"))
            assertNoForbiddenFqns("non-persistence leadership..", nonPersistenceLeadershipFiles, listOf("java.sql"))
        }

        test("health.. remains pure and framework-free") {
            val healthFiles = filesInPackageOrSubpackages("$ROOT_PKG.health")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.adapter",
                    "$ROOT_PKG.auth",
                    "$ROOT_PKG.webhook",
                    "$ROOT_PKG.backup",
                    "$ROOT_PKG.artwork",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.scheduler",
                    "$ROOT_PKG.leadership",
                    "$ROOT_PKG.metrics",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.config",
                )
            assertNoForbiddenImports("health..", healthFiles, forbidden)
            assertNoForbiddenFqns("health..", healthFiles, forbidden)
        }

        test("domain and subsystem packages never import runtime composition bundles") {
            val nonCompositionFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.domain") +
                    filesInPackageOrSubpackages("$ROOT_PKG.adapter") +
                    filesInPackageOrSubpackages("$ROOT_PKG.session") +
                    filesInPackageOrSubpackages("$ROOT_PKG.library") +
                    filesInPackageOrSubpackages("$ROOT_PKG.persistence") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics") +
                    filesInPackageOrSubpackages("$ROOT_PKG.importer") +
                    filesInPackageOrSubpackages("$ROOT_PKG.service") +
                    filesInPackageOrSubpackages("$ROOT_PKG.auth") +
                    filesInPackageOrSubpackages("$ROOT_PKG.webhook") +
                    filesInPackageOrSubpackages("$ROOT_PKG.backup") +
                    filesInPackageOrSubpackages("$ROOT_PKG.artwork") +
                    filesInPackageOrSubpackages("$ROOT_PKG.scheduler") +
                    filesInPackageOrSubpackages("$ROOT_PKG.leadership") +
                    filesInPackageOrSubpackages("$ROOT_PKG.health") +
                    filesInPackageOrSubpackages("$ROOT_PKG.integration") +
                    filesInPackageOrSubpackages("$ROOT_PKG.canonical") +
                    filesInPackageOrSubpackages("$ROOT_PKG.requests") +
                    filesInPackageOrSubpackages("$ROOT_PKG.issues")
            val forbidden = listOf("$ROOT_PKG.runtime")
            assertNoForbiddenImports("domain/subsystem packages -> runtime..", nonCompositionFiles, forbidden)
            assertNoForbiddenFqns("domain/subsystem packages -> runtime..", nonCompositionFiles, forbidden)
        }

        test("config.. has zero Ktor, Exposed, SQL, or DatabaseFactory imports") {
            val files = filesInPackageOrSubpackages("$ROOT_PKG.config")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.persistence.DatabaseFactory",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                )
            assertNoForbiddenImports("config..", files, forbidden)
            assertNoForbiddenFqns("config..", files, forbidden)
        }

        test("Konsist scans production sources across all 10 Gradle subprojects and locks module boundaries") {
            val expectedModules =
                listOf(
                    "miru-core",
                    "miru-runtime",
                    "miru-services",
                    "miru-auth",
                    "miru-analytics",
                    "miru-persistence",
                    "miru-adapters",
                    "miru-importers",
                    "miru-api",
                    "miru-app",
                )
            expectedModules.forEach { moduleName ->
                val moduleFiles = productionFiles.filter { it.moduleName == moduleName }
                withClue("Expected Konsist to discover production Kotlin files in Gradle module '$moduleName'") {
                    moduleFiles.shouldNotBeEmpty()
                }
            }

            // :miru-core stays pure JVM domain with zero FFM, Ktor, Exposed, or runtime/service leaks
            val coreFiles = productionFiles.filter { it.moduleName == "miru-core" }
            val forbiddenInCore =
                listOf(
                    "java.lang.foreign",
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "org.bouncycastle",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.adapter.runtime",
                    "$ROOT_PKG.library.collector",
                    "$ROOT_PKG.scheduler.engine",
                    "$ROOT_PKG.webhook.engine",
                    "$ROOT_PKG.webhook.inbound.engine",
                    "$ROOT_PKG.notification.engine",
                    "$ROOT_PKG.backup.engine",
                    "$ROOT_PKG.session.SessionStateEngine",
                )
            assertNoForbiddenImports("miru-core purity", coreFiles, forbiddenInCore)
            assertNoForbiddenFqns("miru-core purity", coreFiles, forbiddenInCore)

            // :miru-runtime depends strictly on :miru-core (never :miru-services, :miru-api, :miru-persistence internals, or Ktor)
            val runtimeBuildScript = readRepoBuildScript("miru-runtime/build.gradle.kts")
            withClue("miru-runtime/build.gradle.kts must not depend on :miru-services or :miru-persistence for main sources") {
                NON_TEST_PERSISTENCE_PROJECT_DEP_REGEX.containsMatchIn(runtimeBuildScript) shouldBe false
                Regex("""project\s*\(\s*":miru-services"\s*\)""").containsMatchIn(runtimeBuildScript) shouldBe false
            }
            val runtimeModuleFiles = productionFiles.filter { it.moduleName == "miru-runtime" }
            val forbiddenInRuntime =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.persistence.exposed",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                ) + providerAdapterPackages
            assertNoForbiddenImports("miru-runtime -> upper/provider layers", runtimeModuleFiles, forbiddenInRuntime)
            assertNoForbiddenFqns("miru-runtime -> upper/provider layers", runtimeModuleFiles, forbiddenInRuntime)

            // :miru-services depends strictly on :miru-core and :miru-runtime (never Ktor, Exposed, HTTP, or :miru-persistence internals)
            val servicesBuildScript = readRepoBuildScript("miru-services/build.gradle.kts")
            withClue("miru-services/build.gradle.kts must not depend on :miru-persistence or :miru-api for main sources") {
                NON_TEST_PERSISTENCE_PROJECT_DEP_REGEX.containsMatchIn(servicesBuildScript) shouldBe false
                Regex("""project\s*\(\s*":miru-api"\s*\)""").containsMatchIn(servicesBuildScript) shouldBe false
            }
            val servicesModuleFiles = productionFiles.filter { it.moduleName == "miru-services" }
            val forbiddenInServices =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.persistence.exposed",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                ) + providerAdapterPackages
            assertNoForbiddenImports("miru-services -> upper/provider layers", servicesModuleFiles, forbiddenInServices)
            assertNoForbiddenFqns("miru-services -> upper/provider layers", servicesModuleFiles, forbiddenInServices)

            // :miru-persistence depends strictly on :miru-core (never :miru-analytics or :miru-importers)
            val persistenceFiles = productionFiles.filter { it.moduleName == "miru-persistence" }
            val forbiddenInPersistence =
                listOf(
                    "$ROOT_PKG.analytics.service",
                    "$ROOT_PKG.analytics.patterns",
                    "$ROOT_PKG.analytics.cache",
                    "$ROOT_PKG.analytics.http",
                    "$ROOT_PKG.importer",
                )
            assertNoForbiddenImports("miru-persistence -> analytics/importers", persistenceFiles, forbiddenInPersistence)
            assertNoForbiddenFqns("miru-persistence -> analytics/importers", persistenceFiles, forbiddenInPersistence)

            // :miru-importers depends on :miru-core ports, never on :miru-persistence compile/runtime internals
            val importersBuildScript = readRepoBuildScript("miru-importers/build.gradle.kts")
            withClue("miru-importers/build.gradle.kts must not depend on :miru-persistence for main sources") {
                NON_TEST_PERSISTENCE_PROJECT_DEP_REGEX.containsMatchIn(importersBuildScript) shouldBe false
            }
            val importerModuleFiles = productionFiles.filter { it.moduleName == "miru-importers" }
            val forbiddenInImporters =
                listOf(
                    "org.jetbrains.exposed",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence.DatabaseFactory",
                    "$ROOT_PKG.persistence.DatabaseHandle",
                    "$ROOT_PKG.persistence.exposed",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.persistence.leadership",
                )
            assertNoForbiddenImports("miru-importers -> persistence internals", importerModuleFiles, forbiddenInImporters)
            assertNoForbiddenFqns("miru-importers -> persistence internals", importerModuleFiles, forbiddenInImporters)

            // :miru-api depends only on :miru-core importer ports, never on :miru-importers
            val apiBuildScript = readRepoBuildScript("miru-api/build.gradle.kts")
            withClue("miru-api/build.gradle.kts must not depend on :miru-importers") {
                ANY_IMPORTERS_PROJECT_DEP_REGEX.containsMatchIn(apiBuildScript) shouldBe false
            }
            val apiModuleFiles = productionFiles.filter { it.moduleName == "miru-api" }
            assertNoForbiddenImports(
                scopeLabel = "miru-api -> concrete importers",
                files = apiModuleFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp -> matchesPrefix(imp, "$ROOT_PKG.importer.port") },
            )
            assertNoForbiddenFqns(
                scopeLabel = "miru-api -> concrete importers",
                files = apiModuleFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreFqn = { _, fqn -> matchesPrefix(fqn, "$ROOT_PKG.importer.port") },
            )

            // Importer CLIs live in :miru-app composition root (never :miru-importers)
            val importerCliFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.cli")
            withClue("importer.cli.. must live strictly in :miru-app") {
                importerCliFiles.shouldNotBeEmpty()
                importerCliFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-app")
            }

            // Metrics binders depend on MiruMetricNames / MetricTagNormalizer, never back on MiruMetricsService
            val metricBinderFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.metrics")
                    .filter { it.nameWithExtension.endsWith("MetricsBinder.kt") }
            withClue("Expected metrics binder files under $ROOT_PKG.metrics") {
                metricBinderFiles.shouldNotBeEmpty()
            }
            val binderBackReferences =
                metricBinderFiles.mapNotNull { file ->
                    if (Regex("""\bMiruMetricsService\b""").containsMatchIn(stripCommentsAndStrings(file.text))) {
                        file.nameWithExtension
                    } else {
                        null
                    }
                }
            withClue(
                "Metrics binders must reference MiruMetricNames / MetricTagNormalizer instead of MiruMetricsService:\n" +
                    binderBackReferences.joinToString("\n"),
            ) {
                binderBackReferences.shouldBeEmpty()
            }
        }

        test("service.., analytics.service.., and analytics.cache.. have zero HTTP DTO or route imports") {
            val files =
                filesInPackageOrSubpackages("$ROOT_PKG.service") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.service") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.cache")
            val forbidden = listOf("$ROOT_PKG.http", "$ROOT_PKG.analytics.http")
            assertNoForbiddenImports("service.., analytics.service.., analytics.cache.. -> http/analytics.http", files, forbidden)
            assertNoForbiddenFqns("service.., analytics.service.., analytics.cache.. -> http/analytics.http", files, forbidden)
        }

        test("integration root contracts have zero Ktor, Exposed, SQL, persistence, HTTP, analytics, service, or runtime imports") {
            val files = filesInExactPackage("$ROOT_PKG.integration")
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.integration.http",
                )
            assertNoForbiddenImports("integration (pure contracts)", files, forbidden)
            assertNoForbiddenFqns("integration (pure contracts)", files, forbidden)

            val subpackageViolations =
                files.flatMap { file ->
                    file.imports
                        .map { it.name }
                        .filter { it.startsWith("$ROOT_PKG.integration.") && it.substringAfter("$ROOT_PKG.integration.").contains('.') }
                        .map { "${file.nameWithExtension} -> $it" }
                }
            withClue(
                "integration root contracts must not import concrete integration subpackages:\n" +
                    subpackageViolations.joinToString("\n"),
            ) {
                subpackageViolations.shouldBeEmpty()
            }
        }

        test("integration.http.. and concrete providers isolate persistence, HTTP, analytics, session, media adapters, and siblings") {
            val sharedForbidden =
                listOf(
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.runtime",
                ) + providerAdapterPackages
            val integrationHttpFiles = filesInPackageOrSubpackages("$ROOT_PKG.integration.http")
            assertNoForbiddenImports("integration.http..", integrationHttpFiles, sharedForbidden)
            assertNoForbiddenFqns("integration.http..", integrationHttpFiles, sharedForbidden)

            val providerPackages = integrationSubpackages.filter { it != "$ROOT_PKG.integration.http" }
            providerPackages.forEach { providerPkg ->
                val siblingPackages = providerPackages.filterNot { it == providerPkg }
                val providerFiles = filesInPackageOrSubpackages(providerPkg)
                assertNoForbiddenImports(providerPkg, providerFiles, sharedForbidden + siblingPackages)
                assertNoForbiddenFqns(providerPkg, providerFiles, sharedForbidden + siblingPackages)
            }
        }

        test("core and analytics services never import integration.http.. or concrete integration providers") {
            val files =
                filesInPackageOrSubpackages("$ROOT_PKG.service") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.service") +
                    filesInPackageOrSubpackages("$ROOT_PKG.analytics.patterns")
            val forbiddenSubpackages = integrationSubpackages.ifEmpty { listOf("$ROOT_PKG.integration.http") }
            assertNoForbiddenImports(
                "service.., analytics.service.., analytics.patterns.. -> concrete integration adapters",
                files,
                forbiddenSubpackages,
            )
            assertNoForbiddenFqns(
                "service.., analytics.service.., analytics.patterns.. -> concrete integration adapters",
                files,
                forbiddenSubpackages,
            )
        }

        test("canonical.., requests.., and issues.. SPI packages stay pure inside :miru-core with zero framework or vendor imports") {
            val spiFiles =
                filesInPackageOrSubpackages("$ROOT_PKG.canonical") +
                    filesInPackageOrSubpackages("$ROOT_PKG.requests") +
                    filesInPackageOrSubpackages("$ROOT_PKG.issues")
            withClue("canonical.., requests.., and issues.. must live strictly in :miru-core") {
                spiFiles.shouldNotBeEmpty()
                spiFiles.map { it.moduleName }.distinct() shouldBe listOf("miru-core")
            }
            val forbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.adapter",
                    "$ROOT_PKG.persistence",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.service",
                    "$ROOT_PKG.runtime",
                    "$ROOT_PKG.integration",
                    "$ROOT_PKG.session",
                    "$ROOT_PKG.library",
                    "$ROOT_PKG.importer",
                    "$ROOT_PKG.webhook",
                ) + providerAdapterPackages + integrationSubpackages
            assertNoForbiddenImports("canonical.., requests.., issues.. (pure SPI)", spiFiles, forbidden)
            assertNoForbiddenFqns("canonical.., requests.., issues.. (pure SPI)", spiFiles, forbidden)
        }

        test("importer.server.. stays provider-agnostic and isolated from concrete media adapters and sibling importers") {
            val streamystatsFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.streamystats")
            assertNoForbiddenImports(
                scopeLabel = "importer.streamystats..",
                files = streamystatsFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.streamystats")
                },
            )

            val serverImporterFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.server")
            val forbidden =
                listOf(
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                ) + providerAdapterPackages
            assertNoForbiddenImports("importer.server..", serverImporterFiles, forbidden)
            assertNoForbiddenFqns("importer.server..", serverImporterFiles, forbidden)
            assertNoForbiddenImports(
                scopeLabel = "importer.server.. -> sibling importers",
                files = serverImporterFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.server")
                },
            )
        }

        test("importer.reconcile.. stays isolated from sibling importers and concrete media adapters") {
            val reconcileFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.reconcile")
            val forbidden =
                listOf(
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                ) + providerAdapterPackages
            assertNoForbiddenImports("importer.reconcile..", reconcileFiles, forbidden)
            assertNoForbiddenFqns("importer.reconcile..", reconcileFiles, forbidden)
            assertNoForbiddenImports(
                scopeLabel = "importer.reconcile.. -> sibling importers",
                files = reconcileFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.port") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.reconcile")
                },
            )
        }

        test("production Kotlin files never use runCatching (use Either.catch)") {
            val violations =
                productionFiles.mapNotNull { file ->
                    val stripped = stripCommentsAndStrings(file.text)
                    if (RUN_CATCHING_CALL_REGEX.containsMatchIn(stripped)) {
                        "${file.moduleName}/${file.nameWithExtension} (${file.packagee?.name})"
                    } else {
                        null
                    }
                }
            withClue(
                "runCatching swallows CancellationException and Arrow Raise short-circuiting; use Either.catch:\n" +
                    violations.joinToString("\n"),
            ) {
                violations.shouldBeEmpty()
            }
        }

        test("production Kotlin file size stays within $MAX_PRODUCTION_FILE_LINES LOC budget (MRU-314 ratchet)") {
            val actualLineCounts: Map<String, Int> =
                productionFiles.associate { file ->
                    "${file.moduleName}/${file.nameWithExtension}" to countLines(file.text)
                }

            val unexpectedLargeFiles =
                actualLineCounts.entries
                    .filter { (key, lines) -> lines > MAX_PRODUCTION_FILE_LINES && key !in LEGACY_LARGE_PRODUCTION_FILE_CEILINGS }
                    .sortedByDescending { it.value }
                    .map { (key, lines) -> "$key ($lines LOC > $MAX_PRODUCTION_FILE_LINES)" }

            val grownLegacyFiles =
                LEGACY_LARGE_PRODUCTION_FILE_CEILINGS.entries.mapNotNull { (key, ceiling) ->
                    val actual = actualLineCounts[key] ?: return@mapNotNull null
                    if (actual > ceiling) "$key grew from ceiling $ceiling to $actual LOC" else null
                }

            val resolvedLegacyFiles =
                LEGACY_LARGE_PRODUCTION_FILE_CEILINGS.entries.mapNotNull { (key, _) ->
                    val actual = actualLineCounts[key]
                    when {
                        actual == null -> "$key no longer exists (remove from LEGACY_LARGE_PRODUCTION_FILE_CEILINGS)"
                        actual <= MAX_PRODUCTION_FILE_LINES ->
                            "$key is now $actual LOC <= $MAX_PRODUCTION_FILE_LINES (remove from LEGACY_LARGE_PRODUCTION_FILE_CEILINGS)"
                        else -> null
                    }
                }

            withClue(
                buildString {
                    if (unexpectedLargeFiles.isNotEmpty()) {
                        appendLine("New production files exceeding $MAX_PRODUCTION_FILE_LINES LOC are forbidden:")
                        unexpectedLargeFiles.forEach { appendLine("  + $it") }
                    }
                    if (grownLegacyFiles.isNotEmpty()) {
                        appendLine("Pre-existing large files must not grow past their frozen ceiling:")
                        grownLegacyFiles.forEach { appendLine("  + $it") }
                    }
                    if (resolvedLegacyFiles.isNotEmpty()) {
                        appendLine("Tighten LEGACY_LARGE_PRODUCTION_FILE_CEILINGS — resolved entries:")
                        resolvedLegacyFiles.forEach { appendLine("  - $it") }
                    }
                },
            ) {
                unexpectedLargeFiles.shouldBeEmpty()
                grownLegacyFiles.shouldBeEmpty()
                resolvedLegacyFiles.shouldBeEmpty()
            }
        }

        test("exitProcess is restricted strictly to entrypoint and CLI files") {
            val violations =
                productionFiles.mapNotNull { file ->
                    val isAllowedEntrypoint =
                        file.nameWithExtension == "Application.kt" || file.nameWithExtension.endsWith("Cli.kt")
                    if (isAllowedEntrypoint) {
                        return@mapNotNull null
                    }
                    val hasImport = file.imports.any { it.name == "kotlin.system.exitProcess" }
                    val hasCall = EXIT_PROCESS_CALL_REGEX.containsMatchIn(stripCommentsAndStrings(file.text))
                    if (hasImport || hasCall) {
                        "${file.nameWithExtension} (${file.packagee?.name})"
                    } else {
                        null
                    }
                }
            withClue("exitProcess must only be called from Application.kt or *Cli.kt:\n${violations.joinToString("\n")}") {
                violations.shouldBeEmpty()
            }
        }

        test("weak cryptographic digests (MD5/SHA-1) are restricted strictly to private SubsonicAuthSigner wire auth") {
            val fileViolations =
                productionFiles.mapNotNull { file ->
                    val isSubsonicAuthSigner =
                        file.moduleName == "miru-adapters" &&
                            file.packagee?.name == "$ROOT_PKG.adapter.subsonic" &&
                            file.nameWithExtension == "SubsonicAuthSigner.kt"
                    if (isSubsonicAuthSigner) {
                        return@mapNotNull null
                    }
                    if (WEAK_DIGEST_REGEX.containsMatchIn(stripComments(file.text))) {
                        "${file.moduleName}/${file.nameWithExtension} (${file.packagee?.name})"
                    } else {
                        null
                    }
                }
            withClue(
                "Weak MessageDigest algorithms (MD2/MD5/SHA-1) are forbidden outside SubsonicAuthSigner.kt:\n" +
                    fileViolations.joinToString("\n"),
            ) {
                fileViolations.shouldBeEmpty()
            }

            val subsonicAuthSigner =
                productionFiles.single {
                    it.moduleName == "miru-adapters" &&
                        it.packagee?.name == "$ROOT_PKG.adapter.subsonic" &&
                        it.nameWithExtension == "SubsonicAuthSigner.kt"
                }
            val exposedWeakDigestFunctions =
                subsonicAuthSigner
                    .functions(includeNested = true, includeLocal = false)
                    .filter { fn -> WEAK_DIGEST_REGEX.containsMatchIn(stripComments(fn.text)) && !fn.hasPrivateModifier }
                    .map { fn -> "${fn.name}()" }
            withClue(
                "MD5 inside SubsonicAuthSigner.kt must remain strictly private (never exposed as a reusable helper):\n" +
                    exposedWeakDigestFunctions.joinToString("\n"),
            ) {
                exposedWeakDigestFunctions.shouldBeEmpty()
            }
        }

        test("split-package ratchet prevents new packages from spanning multiple Gradle modules (MRU-307)") {
            val actualSplitPackages: Map<String, Set<String>> =
                productionFiles
                    .mapNotNull { file -> file.packagee?.name?.let { pkg -> pkg to file.moduleName } }
                    .groupBy(keySelector = { it.first }, valueTransform = { it.second })
                    .mapValues { (_, mods) -> mods.toSet() }
                    .filterValues { it.size > 1 }

            val unexpectedPackages = (actualSplitPackages.keys - ALLOWED_SPLIT_PACKAGES.keys).sorted()
            val expandedPackages =
                actualSplitPackages.entries.mapNotNull { (pkg, mods) ->
                    val allowed = ALLOWED_SPLIT_PACKAGES[pkg] ?: return@mapNotNull null
                    val extra = (mods - allowed).sorted()
                    if (extra.isNotEmpty()) "$pkg gained module(s): $extra" else null
                }
            val resolvedPackages = (ALLOWED_SPLIT_PACKAGES.keys - actualSplitPackages.keys).sorted()
            val shrunkPackages =
                ALLOWED_SPLIT_PACKAGES.entries.mapNotNull { (pkg, allowed) ->
                    val actual = actualSplitPackages[pkg] ?: return@mapNotNull null
                    val removed = (allowed - actual).sorted()
                    if (removed.isNotEmpty()) "$pkg no longer spans $removed (update ALLOWED_SPLIT_PACKAGES)" else null
                }

            withClue(
                buildString {
                    if (unexpectedPackages.isNotEmpty()) {
                        appendLine("New split packages across Gradle modules are forbidden:")
                        unexpectedPackages.forEach { pkg -> appendLine("  + $pkg -> ${actualSplitPackages[pkg]}") }
                    }
                    if (expandedPackages.isNotEmpty()) {
                        appendLine("Existing split packages must not expand to additional Gradle modules:")
                        expandedPackages.forEach { appendLine("  + $it") }
                    }
                    if (resolvedPackages.isNotEmpty() || shrunkPackages.isNotEmpty()) {
                        appendLine("Tighten ALLOWED_SPLIT_PACKAGES ratchet (MRU-307) — resolved/shrunk entries:")
                        resolvedPackages.forEach { appendLine("  - $it") }
                        shrunkPackages.forEach { appendLine("  - $it") }
                    }
                },
            ) {
                unexpectedPackages.shouldBeEmpty()
                expandedPackages.shouldBeEmpty()
                resolvedPackages.shouldBeEmpty()
                shrunkPackages.shouldBeEmpty()
                actualSplitPackages shouldBe ALLOWED_SPLIT_PACKAGES
            }
        }

        test("StatsInvalidating* repository decorators explicitly override every write-port member (CQRS safety)") {
            val interfacesByName = productionScope.interfaces().associateBy { it.name }

            fun collectWriteInterfaces(startNames: Collection<String>): Set<String> {
                val visited = linkedSetOf<String>()
                val queue = ArrayDeque(startNames)
                val writeInterfaces = linkedSetOf<String>()
                while (queue.isNotEmpty()) {
                    val name = queue.removeFirst()
                    if (!visited.add(name)) continue
                    if (name.endsWith("WriteRepository")) {
                        writeInterfaces += name
                    }
                    interfacesByName[name]?.parents()?.forEach { parent ->
                        queue.addLast(parent.name)
                    }
                }
                return writeInterfaces
            }

            val statsInvalidatingClasses =
                productionScope
                    .classes()
                    .filter { it.name.startsWith("StatsInvalidating") }
            withClue("Expected StatsInvalidating* decorator classes in production sources") {
                statsInvalidatingClasses.shouldNotBeEmpty()
            }

            val violations = mutableListOf<String>()
            for (cls in statsInvalidatingClasses) {
                if (cls.name == "StatsInvalidatingPlaybackHistoryRepository") {
                    val playbackWriteDelegation =
                        cls.parents().firstOrNull { it.name == "PlaybackWriteRepository" }
                    if (playbackWriteDelegation == null || !playbackWriteDelegation.text.contains("by writeDelegate")) {
                        violations += "${cls.name} must delegate PlaybackWriteRepository strictly via writeDelegate"
                    }
                    continue
                }

                val directParents = cls.parents()
                val writeInterfaces = collectWriteInterfaces(directParents.map { it.name })
                if (writeInterfaces.isEmpty()) {
                    violations += "${cls.name} does not implement any *WriteRepository port"
                    continue
                }

                // Never delegate a write or composite repository directly via `by ...`
                for (parent in directParents) {
                    if (parent.text.contains(" by ")) {
                        val delegatedWrites = collectWriteInterfaces(listOf(parent.name))
                        if (delegatedWrites.isNotEmpty()) {
                            violations += "${cls.name} delegates ${parent.name} (${delegatedWrites.joinToString()}) via `by`"
                        }
                    }
                }

                val overriddenFunctions =
                    cls
                        .functions(includeNested = false, includeLocal = false)
                        .filter { it.hasOverrideModifier }
                        .map { it.name }
                        .toSet()
                val overriddenProperties =
                    cls
                        .properties(includeNested = false)
                        .filter { it.hasOverrideModifier }
                        .map { it.name }
                        .toSet()

                for (writeIfaceName in writeInterfaces) {
                    val writeIface = interfacesByName[writeIfaceName] ?: continue
                    for (fn in writeIface.functions(includeNested = false, includeLocal = false)) {
                        if (fn.name !in overriddenFunctions) {
                            violations += "${cls.name} is missing explicit override for $writeIfaceName.${fn.name}()"
                        }
                    }
                    for (prop in writeIface.properties(includeNested = false)) {
                        if (prop.name !in overriddenProperties) {
                            violations += "${cls.name} is missing explicit override for $writeIfaceName.${prop.name}"
                        }
                    }
                }
            }

            withClue(
                "Every StatsInvalidating* decorator must explicitly override all members of its *WriteRepository port(s):\n" +
                    violations.joinToString("\n"),
            ) {
                violations.shouldBeEmpty()
            }
        }
    })

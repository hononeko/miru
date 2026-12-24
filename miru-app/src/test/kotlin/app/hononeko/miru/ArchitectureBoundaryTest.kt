package app.hononeko.miru

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty

private const val ROOT_PKG = "app.hononeko.miru"

/**
 * Hexagonal architecture boundary tests (MRU-236 Phase 1) locking Miru's package dependency DAG
 * in-place ahead of Phase 2 coarse Gradle subproject extraction (MRU-237).
 */
class ArchitectureBoundaryTest :
    FunSpec({
        val productionFiles: List<KoFileDeclaration> = Konsist.scopeFromProduction().files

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
            ignoreImport: (String) -> Boolean = { false },
        ) {
            withClue("$scopeLabel must contain at least one production file") {
                files.shouldNotBeEmpty()
            }
            val violations =
                files.flatMap { file ->
                    val badImports =
                        file.imports
                            .map { it.name }
                            .filterNot(ignoreImport)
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
        ) {
            val fqnRegex = Regex("""\b(app\.hononeko\.miru\.[A-Za-z0-9_.]+)""")
            val violations =
                files.flatMap { file ->
                    val pkg = file.packagee?.name.orEmpty()
                    val nonHeaderLines =
                        file.text
                            .lineSequence()
                            .filterNot { line ->
                                val trimmed = line.trimStart()
                                trimmed.startsWith("package ") ||
                                    trimmed.startsWith("import ") ||
                                    trimmed.startsWith("//") ||
                                    trimmed.startsWith("*") ||
                                    trimmed.startsWith("/*")
                            }
                    nonHeaderLines
                        .flatMap { line -> fqnRegex.findAll(line).map { it.groupValues[1] } }
                        .filterNot { it == pkg }
                        .filter { fqn -> forbiddenPrefixes.any { prefix -> matchesPrefix(fqn, prefix) } }
                        .distinct()
                        .map { fqn -> "${file.nameWithExtension} ($pkg) -> FQN $fqn" }
                        .toList()
                }
            withClue("Forbidden fully-qualified references in $scopeLabel:\n${violations.joinToString("\n")}") {
                violations.shouldBeEmpty()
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
                    "$ROOT_PKG.adapter.http",
                    "$ROOT_PKG.adapter.runtime",
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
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
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
            assertNoForbiddenImports("session.. & library..", files, forbidden)
            assertNoForbiddenFqns("session.. & library..", files, forbidden)
        }

        test("concrete media adapters (plex, jellyfin, silo, opensubsonic, navidrome) and shared subsonic core stay isolated") {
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
            val concreteProviders =
                listOf(
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
            concreteProviders.forEach { providerPkg ->
                val files = filesInPackageOrSubpackages(providerPkg)
                val siblings = concreteProviders.filterNot { it == providerPkg }
                val forbidden = sharedForbidden + siblings
                assertNoForbiddenImports("$providerPkg..", files, forbidden)
                assertNoForbiddenFqns("$providerPkg..", files, forbidden)
            }

            val subsonicFiles = filesInPackageOrSubpackages("$ROOT_PKG.adapter.subsonic")
            val subsonicForbidden = sharedForbidden + concreteProviders
            assertNoForbiddenImports("adapter.subsonic..", subsonicFiles, subsonicForbidden)
            assertNoForbiddenFqns("adapter.subsonic..", subsonicFiles, subsonicForbidden)
        }

        test("importer.core.. is source-agnostic and Tautulli/Tracearr/Server importers do not cross-import") {
            val coreFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.core")
            assertNoForbiddenImports(
                scopeLabel = "importer.core..",
                files = coreFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { matchesPrefix(it, "$ROOT_PKG.importer.core") },
            )

            val coreModuleImporterFiles = coreFiles.filter { it.moduleName == "miru-core" }
            val coreModuleForbidden =
                listOf(
                    "io.ktor",
                    "org.jetbrains.exposed",
                    "java.sql",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
            assertNoForbiddenImports("miru-core importer.core..", coreModuleImporterFiles, coreModuleForbidden)
            assertNoForbiddenFqns("miru-core importer.core..", coreModuleImporterFiles, coreModuleForbidden)

            val tautulliFiles = filesInExactPackage("$ROOT_PKG.importer")
            assertNoForbiddenImports(
                scopeLabel = "importer (Tautulli)",
                files = tautulliFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer.tracearr", "$ROOT_PKG.importer.server"),
            )

            val tracearrFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.tracearr")
            assertNoForbiddenImports(
                scopeLabel = "importer.tracearr..",
                files = tracearrFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = {
                    matchesPrefix(it, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(it, "$ROOT_PKG.importer.tracearr")
                },
            )

            val serverImporterFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.server")
            assertNoForbiddenImports(
                scopeLabel = "importer.server..",
                files = serverImporterFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = {
                    matchesPrefix(it, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(it, "$ROOT_PKG.importer.server")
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
                        "$ROOT_PKG.adapter.plex",
                        "$ROOT_PKG.adapter.jellyfin",
                        "$ROOT_PKG.adapter.silo",
                        "$ROOT_PKG.adapter.subsonic",
                        "$ROOT_PKG.adapter.opensubsonic",
                        "$ROOT_PKG.adapter.navidrome",
                        "$ROOT_PKG.adapter.dispatcharr",
                    ),
            )

            val sourceImporterFiles =
                filesInExactPackage("$ROOT_PKG.importer") +
                    filesInPackageOrSubpackages("$ROOT_PKG.importer.tracearr")
            val forbiddenForSourceImporters =
                listOf(
                    "$ROOT_PKG.persistence.model",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.repository",
                    "$ROOT_PKG.persistence.rollup",
                    "$ROOT_PKG.analytics",
                    "$ROOT_PKG.session",
                )
            assertNoForbiddenImports("Tautulli & Tracearr importers (ACL)", sourceImporterFiles, forbiddenForSourceImporters)
            assertNoForbiddenFqns("Tautulli & Tracearr importers (ACL)", sourceImporterFiles, forbiddenForSourceImporters)
        }

        test("persistence.model.. has zero Exposed, Ktor, HTTP, webhook, service, or analytics imports") {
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
            assertNoForbiddenImports("persistence.model..", files, forbidden)
            assertNoForbiddenFqns("persistence.model..", files, forbidden)
        }

        test("persistence.repository.. has zero analytics.service, HTTP, or concrete media-server adapter imports") {
            val files = filesInPackageOrSubpackages("$ROOT_PKG.persistence.repository")
            val forbidden =
                listOf(
                    "$ROOT_PKG.analytics.service",
                    "$ROOT_PKG.http",
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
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
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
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
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
            assertNoForbiddenImports("analytics.patterns.. & analytics.service..", files, forbidden)
            assertNoForbiddenFqns("analytics.patterns.. & analytics.service..", files, forbidden)
        }

        test("CQRS read-only analytics and read services never import PlaybackWriteRepository or composite PlaybackHistoryRepository") {
            val forbiddenWriteAndCompositePorts =
                listOf(
                    "$ROOT_PKG.persistence.repository.PlaybackWriteRepository",
                    "$ROOT_PKG.persistence.repository.ExposedPlaybackWriteRepository",
                    "$ROOT_PKG.persistence.repository.PlaybackHistoryRepository",
                    "$ROOT_PKG.persistence.repository.ExposedPlaybackHistoryRepository",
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
                    "$ROOT_PKG.persistence.repository.ExposedPlaybackWriteRepository",
                    "$ROOT_PKG.persistence.exposedQuery",
                ),
            )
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
                    filesInPackageOrSubpackages("$ROOT_PKG.integration")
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

        test("Konsist scans production sources across all 5 coarse Gradle subprojects") {
            val expectedModules = listOf("miru-core", "miru-analytics", "miru-persistence", "miru-api", "miru-app")
            expectedModules.forEach { moduleName ->
                val moduleFiles = productionFiles.filter { it.moduleName == moduleName }
                withClue("Expected Konsist to discover production Kotlin files in Gradle module '$moduleName'") {
                    moduleFiles.shouldNotBeEmpty()
                }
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
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                )
            val integrationHttpFiles = filesInPackageOrSubpackages("$ROOT_PKG.integration.http")
            assertNoForbiddenImports("integration.http..", integrationHttpFiles, sharedForbidden)
            assertNoForbiddenFqns("integration.http..", integrationHttpFiles, sharedForbidden)

            val providerPackages =
                productionFiles
                    .mapNotNull { it.packagee?.name }
                    .filter { it.startsWith("$ROOT_PKG.integration.") }
                    .map { pkg -> "$ROOT_PKG.integration.${pkg.removePrefix("$ROOT_PKG.integration.").substringBefore('.')}" }
                    .filter { it != "$ROOT_PKG.integration.http" }
                    .distinct()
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
            val forbiddenSubpackages =
                productionFiles
                    .mapNotNull { it.packagee?.name }
                    .filter { it.startsWith("$ROOT_PKG.integration.") }
                    .distinct()
                    .ifEmpty { listOf("$ROOT_PKG.integration.http") }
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

        test("importer.server.. stays provider-agnostic and isolated from concrete media adapters and sibling importers") {
            val serverImporterFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.server")
            val forbidden =
                listOf(
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                )
            assertNoForbiddenImports("importer.server..", serverImporterFiles, forbidden)
            assertNoForbiddenFqns("importer.server..", serverImporterFiles, forbidden)
            assertNoForbiddenImports(
                scopeLabel = "importer.server.. -> sibling importers",
                files = serverImporterFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = {
                    matchesPrefix(it, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(it, "$ROOT_PKG.importer.server")
                },
            )
        }

        test("importer.reconcile.. stays isolated from sibling importers and concrete media adapters") {
            val reconcileFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.reconcile")
            val forbidden =
                listOf(
                    "$ROOT_PKG.adapter.plex",
                    "$ROOT_PKG.adapter.jellyfin",
                    "$ROOT_PKG.adapter.silo",
                    "$ROOT_PKG.adapter.subsonic",
                    "$ROOT_PKG.adapter.opensubsonic",
                    "$ROOT_PKG.adapter.navidrome",
                    "$ROOT_PKG.adapter.dispatcharr",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
                )
            assertNoForbiddenImports("importer.reconcile..", reconcileFiles, forbidden)
            assertNoForbiddenFqns("importer.reconcile..", reconcileFiles, forbidden)
            assertNoForbiddenImports(
                scopeLabel = "importer.reconcile.. -> sibling importers",
                files = reconcileFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = {
                    matchesPrefix(it, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(it, "$ROOT_PKG.importer.reconcile")
                },
            )
        }
    })

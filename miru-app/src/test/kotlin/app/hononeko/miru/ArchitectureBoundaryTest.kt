package app.hononeko.miru

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe

private const val ROOT_PKG = "app.hononeko.miru"

/**
 * Existing `auth.. -> http..` coupling allowlist:
 * - `AuthMiddleware.kt` and `RouteAuthPolicyAudit.kt` are Ktor HTTP middleware/auditors.
 * - `AuthService.kt` currently returns/accepts HTTP DTOs from `AuthDtos.kt`.
 * TODO(MRU-307): decouple `AuthService` from HTTP DTOs and remove its entries here.
 */
private val ALLOWED_AUTH_HTTP_IMPORTS: Map<String, Set<String>> =
    mapOf(
        "AuthMiddleware.kt" to setOf("$ROOT_PKG.http.respondError"),
        "RouteAuthPolicyAudit.kt" to
            setOf(
                "$ROOT_PKG.http.LeadershipPolicyRouteSelector",
                "$ROOT_PKG.http.RouteLeadershipPolicy",
                "$ROOT_PKG.http.RouteLeadershipPolicyKey",
            ),
        "AuthService.kt" to
            setOf(
                "$ROOT_PKG.http.AccountResponse",
                "$ROOT_PKG.http.LinkedMediaUserDto",
                "$ROOT_PKG.http.PrincipalResponse",
                "$ROOT_PKG.http.UpdateProfileRequest",
                "$ROOT_PKG.http.UpdateUserPreferencesRequest",
                "$ROOT_PKG.http.UserPreferencesResponse",
                "$ROOT_PKG.http.toResponse",
            ),
    )

/**
 * Pre-existing `runCatching` sites inside `suspend`/`either` blocks in legacy importer files.
 * TODO(MRU-304): remove once importer refactoring migrates these to `Either.catch`.
 */
private val LEGACY_IMPORTER_RUN_CATCHING_ALLOWLIST: Set<String> =
    setOf(
        "TautulliImportJobManager.kt",
        "TautulliSqliteReader.kt",
    )

/**
 * Split-package ratchet locking the exact set of packages currently spanning multiple coarse
 * Gradle modules. No new split packages or additional module spreads may be introduced.
 * TODO(MRU-307): shrink and eliminate entries here as packages are consolidated per module.
 */
private val ALLOWED_SPLIT_PACKAGES: Map<String, Set<String>> =
    mapOf(
        "$ROOT_PKG.adapter.runtime" to setOf("miru-app", "miru-core"),
        "$ROOT_PKG.analytics.persistence" to setOf("miru-analytics", "miru-persistence"),
        "$ROOT_PKG.artwork" to setOf("miru-app", "miru-core"),
        "$ROOT_PKG.auth" to setOf("miru-api", "miru-core"),
        "$ROOT_PKG.auth.oidc" to setOf("miru-api", "miru-app"),
        "$ROOT_PKG.backup" to setOf("miru-app", "miru-core"),
        "$ROOT_PKG.importer" to setOf("miru-api", "miru-app"),
        "$ROOT_PKG.importer.core" to setOf("miru-analytics", "miru-app", "miru-core"),
        "$ROOT_PKG.importer.reconcile" to setOf("miru-api", "miru-app"),
        "$ROOT_PKG.importer.server" to setOf("miru-api", "miru-app"),
        "$ROOT_PKG.importer.tracearr" to setOf("miru-api", "miru-app"),
        "$ROOT_PKG.leadership" to setOf("miru-app", "miru-core", "miru-persistence"),
        "$ROOT_PKG.logging" to setOf("miru-app", "miru-core"),
        "$ROOT_PKG.persistence" to setOf("miru-core", "miru-persistence"),
        "$ROOT_PKG.persistence.repository" to setOf("miru-analytics", "miru-core", "miru-persistence"),
        "$ROOT_PKG.scheduler" to setOf("miru-app", "miru-core"),
        "$ROOT_PKG.service" to setOf("miru-analytics", "miru-app", "miru-core"),
        "$ROOT_PKG.webhook" to setOf("miru-app", "miru-core"),
    )

private val BLOCK_COMMENT_REGEX = Regex("""/\*.*?\*/""", setOf(RegexOption.DOT_MATCHES_ALL))
private val TRIPLE_QUOTED_STRING_REGEX = Regex("""["]{3}[\s\S]*?["]{3}""")
private val DOUBLE_QUOTED_STRING_REGEX = Regex(""""(?:\\.|[^"\\])*"""")
private val RUN_CATCHING_CALL_REGEX = Regex("""\brunCatching\b""")
private val EITHER_BLOCK_REGEX = Regex("""\beither\s*\{""")
private val EXIT_PROCESS_CALL_REGEX = Regex("""\bexitProcess\s*\(""")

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
 * coroutine/Arrow safety invariants, and split-package ratchets across all 5 Gradle subprojects.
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
            adapterSubpackages.filterNot { it in setOf("$ROOT_PKG.adapter.http", "$ROOT_PKG.adapter.runtime") }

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
                providerAdapterPackages.none { it == "$ROOT_PKG.adapter.http" || it == "$ROOT_PKG.adapter.runtime" } shouldBe true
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
            val coreFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.core")
            assertNoForbiddenImports(
                scopeLabel = "importer.core..",
                files = coreFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp -> matchesPrefix(imp, "$ROOT_PKG.importer.core") },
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
                ) + providerAdapterPackages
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
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
                        matchesPrefix(imp, "$ROOT_PKG.importer.tracearr")
                },
            )

            val serverImporterFiles = filesInPackageOrSubpackages("$ROOT_PKG.importer.server")
            assertNoForbiddenImports(
                scopeLabel = "importer.server..",
                files = serverImporterFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.importer"),
                ignoreImport = { _, imp ->
                    matchesPrefix(imp, "$ROOT_PKG.importer.core") ||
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

        test("auth.. isolates persistence internals, adapters, backup, importers, and ratchets HTTP DTO coupling") {
            val authFiles = filesInPackageOrSubpackages("$ROOT_PKG.auth")
            val forbidden =
                listOf(
                    "org.jetbrains.exposed",
                    "java.sql",
                    "org.flywaydb",
                    "$ROOT_PKG.persistence.table",
                    "$ROOT_PKG.persistence.rollup",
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
                    "$ROOT_PKG.webhook.WebhookDispatcher",
                    "$ROOT_PKG.webhook.WebhookRail",
                    "$ROOT_PKG.webhook.PinnedWebhookHttpPoster",
                ) + providerAdapterPackages
            assertNoForbiddenImports("auth.. (non-HTTP boundaries)", authFiles, forbidden)
            assertNoForbiddenFqns("auth.. (non-HTTP boundaries)", authFiles, forbidden)

            val allowAuthHttp: (KoFileDeclaration, String) -> Boolean = { file, importName ->
                val allowedForFile = ALLOWED_AUTH_HTTP_IMPORTS[file.nameWithExtension].orEmpty()
                importName in allowedForFile
            }
            assertNoForbiddenImports(
                scopeLabel = "auth.. -> http.. (ratchet)",
                files = authFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.http"),
                ignoreImport = allowAuthHttp,
            )
            assertNoForbiddenFqns(
                scopeLabel = "auth.. -> http.. (ratchet)",
                files = authFiles,
                forbiddenPrefixes = listOf("$ROOT_PKG.http"),
                ignoreFqn = allowAuthHttp,
            )

            // Verify every allowlisted auth -> http entry is still needed so the ratchet tightens in MRU-307
            val staleAuthAllowlist =
                ALLOWED_AUTH_HTTP_IMPORTS.flatMap { (fileName, allowedImports) ->
                    val file = authFiles.firstOrNull { it.nameWithExtension == fileName }
                    val actualImports = file?.imports?.map { it.name }?.toSet().orEmpty()
                    (allowedImports - actualImports).map { "$fileName -> $it" }
                }
            withClue(
                "Stale entries in ALLOWED_AUTH_HTTP_IMPORTS (remove them to tighten the ratchet):\n" +
                    staleAuthAllowlist.joinToString("\n"),
            ) {
                staleAuthAllowlist.shouldBeEmpty()
            }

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

        test("importer.server.. stays provider-agnostic and isolated from concrete media adapters and sibling importers") {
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
                        matchesPrefix(imp, "$ROOT_PKG.importer.reconcile")
                },
            )
        }

        test("production suspend functions and either blocks never use runCatching (use Either.catch)") {
            val allFunctions = productionScope.functions(includeNested = true, includeLocal = true)
            val violations =
                allFunctions.mapNotNull { fn ->
                    val file = fn.containingFile
                    if (file.nameWithExtension in LEGACY_IMPORTER_RUN_CATCHING_ALLOWLIST) {
                        return@mapNotNull null
                    }
                    val stripped = stripCommentsAndStrings(fn.text)
                    val isSuspendOrEither = fn.hasSuspendModifier || EITHER_BLOCK_REGEX.containsMatchIn(stripped)
                    if (isSuspendOrEither && RUN_CATCHING_CALL_REGEX.containsMatchIn(stripped)) {
                        "${file.nameWithExtension} (${file.packagee?.name}) -> ${fn.name}()"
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
    })

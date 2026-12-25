package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.loadEnabledMediaFeatures
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.createCanonicalHistoryImportPort
import app.hononeko.miru.persistence.DatabaseFactory
import arrow.core.Either
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.time.Instant

private const val PLACEHOLDER_TARGET = "placeholder"
private const val DEFAULT_TOKEN_ENV_VAR = "TRACEARR_API_TOKEN"

/**
 * CLI subcommand for importing historical users and playback chains from Tracearr Public API v2:
 * `miru import tracearr --url <baseUrl> [--token-env VAR | --token TOKEN]`
 * `[--list-servers | --map <src>=<dst|placeholder> | --auto-map] [--since <ISO-8601>] [--dry-run]`.
 */
object TracearrCli {
    private const val USAGE =
        "Usage: import tracearr --url <baseUrl> [--token-env <VAR> | --token <TOKEN>] " +
            "[--list-servers | --map <tracearrServerId>=<miruServerId|placeholder>... | --auto-map] " +
            "[--since <ISO-8601>] [--dry-run] [--no-upgrade-sparse] [--no-semantic-dedup]"

    private data class ParsedCliArgs(
        val help: Boolean = false,
        val baseUrl: String = "",
        val token: String? = null,
        val tokenEnvVar: String? = null,
        val listServers: Boolean = false,
        val autoMap: Boolean = false,
        val dryRun: Boolean = false,
        val upgradeSparsePlays: Boolean = true,
        val deduplicateExistingPlays: Boolean = true,
        val sinceMs: Long? = null,
        val mappings: List<TracearrServerMappingRequest> = emptyList(),
    )

    @Suppress("LongMethod")
    fun run(
        args: List<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = ConfigSource.fromClasspathResource(),
        dataSourceFactory: TracearrDataSourceFactory = TracearrPublicApiClient.factory(validateSsrfDns = false),
    ): Int {
        val parsed = parseArgs(args, err) ?: return 1
        if (parsed.help) {
            out.println(USAGE)
            return 0
        }

        val resolvedToken = resolveToken(parsed, env, err) ?: return 1

        val config =
            AppConfigLoader
                .loadDatabaseAndSessionConfig(env = env, hocon = hocon)
                .fold(
                    ifLeft = { error ->
                        err.println("Configuration error: ${error.message}")
                        error.fieldErrors.forEach { (field, detail) ->
                            err.println("  - $field: $detail")
                        }
                        return 1
                    },
                    ifRight = { it },
                )

        val enabledFeatures =
            loadEnabledMediaFeatures(env = env, hocon = hocon)
                .fold(
                    ifLeft = { error ->
                        err.println("Configuration error: ${error.message}")
                        error.fieldErrors.forEach { (field, detail) ->
                            err.println("  - $field: $detail")
                        }
                        return 1
                    },
                    ifRight = { it },
                )
        val featurePolicy = MediaFeaturePolicy(enabledFeatures)

        val dbHandle =
            DatabaseFactory
                .createAndMigrate(config.database)
                .fold(
                    ifLeft = { error ->
                        err.println("Database initialization failed: ${error.message}")
                        return 1
                    },
                    ifRight = { it },
                )

        return dbHandle.use { handle ->
            val importer =
                TracearrImporterService(
                    dataSourceFactory = dataSourceFactory,
                    importPort =
                        createCanonicalHistoryImportPort(
                            handle = handle,
                            includeAuthAccounts = true,
                            featurePolicy = featurePolicy,
                        ),
                    defaultWatchedThresholdPercent = config.session.watchedThresholdPercent,
                )

            if (parsed.listServers) {
                return runInspectCommand(importer, parsed.baseUrl, resolvedToken, out, err)
            }

            val effectiveMappings =
                resolveMappings(importer, parsed, resolvedToken, err)
                    ?: return 1

            val reportResult =
                runBlocking {
                    importer.import(
                        baseUrl = parsed.baseUrl,
                        apiToken = resolvedToken,
                        options =
                            TracearrImportOptions(
                                dryRun = parsed.dryRun,
                                sinceMs = parsed.sinceMs,
                                serverMappings = effectiveMappings,
                                watchedThresholdPercent = config.session.watchedThresholdPercent,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { error ->
                    err.println("Tracearr import failed: ${error.message}")
                    1
                },
                ifRight = { report ->
                    printSummary(report, out)
                    0
                },
            )
        }
    }

    private fun runInspectCommand(
        importer: TracearrImporterService,
        baseUrl: String,
        token: String,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        val result: Either<MiruError, InspectTracearrResponse> =
            runBlocking { importer.inspect(baseUrl = baseUrl, apiToken = token) }
        return result.fold(
            ifLeft = { error ->
                err.println("Tracearr inspect failed: ${error.message}")
                1
            },
            ifRight = { inspect ->
                out.println("Tracearr version: ${inspect.tracearrVersion ?: "unknown"}")
                out.println("Discovered Tracearr servers (${inspect.servers.size}):")
                for (server in inspect.servers) {
                    val statusTag = if (server.supported) "supported" else "unsupported"
                    val historicalTag = if (server.historical) ", historical" else ""
                    val suggestion =
                        server.suggestedMiruServerId?.let { " -> suggested Miru server: $it" }.orEmpty()
                    out.println(
                        "  - ${server.tracearrServerId}  [${server.serverType}$historicalTag, $statusTag]  " +
                            "${server.name}$suggestion",
                    )
                }
                out.println("Configured Miru target servers (${inspect.miruServers.size}):")
                for (target in inspect.miruServers) {
                    val sparseHint =
                        if (target.sparseNativePlayCount > 0L) {
                            " (${target.sparseNativePlayCount} sparse native plays eligible for upgrade)"
                        } else {
                            ""
                        }
                    out.println("  - ${target.id}  [${target.serverType}]  ${target.name}$sparseHint")
                }
                0
            },
        )
    }

    private fun resolveMappings(
        importer: TracearrImporterService,
        parsed: ParsedCliArgs,
        token: String,
        err: PrintStream,
    ): List<TracearrServerMappingRequest>? {
        if (parsed.mappings.isNotEmpty()) return parsed.mappings
        if (!parsed.autoMap) {
            err.println("Specify at least one --map <tracearrServerId>=<miruServerId|placeholder> or pass --auto-map.")
            err.println(USAGE)
            return null
        }

        val inspect =
            runBlocking { importer.inspect(baseUrl = parsed.baseUrl, apiToken = token) }.fold(
                ifLeft = { error ->
                    err.println("Tracearr inspect failed during --auto-map: ${error.message}")
                    return null
                },
                ifRight = { it },
            )
        val supportedServers = inspect.servers.filter { it.supported }
        if (supportedServers.isEmpty()) {
            err.println("No supported Plex or Jellyfin servers were found in Tracearr.")
            return null
        }
        val unmapped = supportedServers.filter { it.suggestedMiruServerId == null }
        if (unmapped.isNotEmpty()) {
            err.println(
                "Cannot --auto-map ambiguous or unmatched Tracearr server(s): " +
                    unmapped.joinToString(", ") { "${it.name} (${it.tracearrServerId})" },
            )
            err.println("Use --list-servers and pass explicit --map <tracearrServerId>=<miruServerId|placeholder> options.")
            return null
        }
        return supportedServers.map { server ->
            TracearrServerMappingRequest(
                tracearrServerId = server.tracearrServerId,
                targetMode = TracearrServerTargetMode.EXISTING_SERVER,
                miruServerId = server.suggestedMiruServerId,
            )
        }
    }

    private fun resolveToken(
        parsed: ParsedCliArgs,
        env: Map<String, String>,
        err: PrintStream,
    ): String? {
        if (parsed.tokenEnvVar != null) {
            val fromEnv = env[parsed.tokenEnvVar]?.trim()?.takeIf { it.isNotEmpty() }
            if (fromEnv == null) {
                err.println("Environment variable '${parsed.tokenEnvVar}' is not set or blank.")
                return null
            }
            return fromEnv
        }
        if (!parsed.token.isNullOrBlank()) {
            return parsed.token.trim()
        }
        val defaultEnv = env[DEFAULT_TOKEN_ENV_VAR]?.trim()?.takeIf { it.isNotEmpty() }
        if (defaultEnv != null) {
            return defaultEnv
        }
        err.println("Missing Tracearr API token. Provide --token-env <VAR>, --token <TOKEN>, or set $DEFAULT_TOKEN_ENV_VAR.")
        err.println(USAGE)
        return null
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun parseArgs(
        args: List<String>,
        err: PrintStream,
    ): ParsedCliArgs? {
        var baseUrl: String? = null
        var token: String? = null
        var tokenEnvVar: String? = null
        var listServers = false
        var autoMap = false
        var dryRun = false
        var upgradeSparsePlays = true
        var deduplicateExistingPlays = true
        var sinceMs: Long? = null
        val mappings = mutableListOf<TracearrServerMappingRequest>()
        var index = 0

        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "--help" || arg == "-h" -> return ParsedCliArgs(help = true)
                arg == "--list-servers" -> listServers = true
                arg == "--auto-map" -> autoMap = true
                arg == "--dry-run" -> dryRun = true
                arg == "--no-upgrade-sparse" -> upgradeSparsePlays = false
                arg == "--no-semantic-dedup" -> deduplicateExistingPlays = false
                arg == "--url" -> {
                    baseUrl = nextValue(args, index, arg, err) ?: return null
                    index++
                }
                arg.startsWith("--url=") -> baseUrl = inlineValue(arg, "--url=", err) ?: return null
                arg == "--token" -> {
                    token = nextValue(args, index, arg, err) ?: return null
                    index++
                }
                arg.startsWith("--token=") -> token = inlineValue(arg, "--token=", err) ?: return null
                arg == "--token-env" -> {
                    tokenEnvVar = nextValue(args, index, arg, err) ?: return null
                    index++
                }
                arg.startsWith("--token-env=") -> tokenEnvVar = inlineValue(arg, "--token-env=", err) ?: return null
                arg == "--since" -> {
                    val raw = nextValue(args, index, arg, err) ?: return null
                    sinceMs = parseSinceOption(raw, err) ?: return null
                    index++
                }
                arg.startsWith("--since=") -> {
                    val raw = inlineValue(arg, "--since=", err) ?: return null
                    sinceMs = parseSinceOption(raw, err) ?: return null
                }
                arg == "--map" -> {
                    val raw = nextValue(args, index, arg, err) ?: return null
                    mappings += parseMappingOption(raw, err) ?: return null
                    index++
                }
                arg.startsWith("--map=") -> {
                    val raw = inlineValue(arg, "--map=", err) ?: return null
                    mappings += parseMappingOption(raw, err) ?: return null
                }
                else -> {
                    err.println("Unknown option '$arg'.")
                    err.println(USAGE)
                    return null
                }
            }
            index++
        }

        if (baseUrl.isNullOrBlank()) {
            err.println("Missing required --url <baseUrl> option.")
            err.println(USAGE)
            return null
        }

        return ParsedCliArgs(
            baseUrl = baseUrl.trim(),
            token = token,
            tokenEnvVar = tokenEnvVar,
            listServers = listServers,
            autoMap = autoMap,
            dryRun = dryRun,
            upgradeSparsePlays = upgradeSparsePlays,
            deduplicateExistingPlays = deduplicateExistingPlays,
            sinceMs = sinceMs,
            mappings = mappings,
        )
    }

    private fun nextValue(
        args: List<String>,
        index: Int,
        flag: String,
        err: PrintStream,
    ): String? {
        val value = args.getOrNull(index + 1)?.trim()
        if (value.isNullOrEmpty()) {
            err.println("Option '$flag' requires a value.")
            return null
        }
        return value
    }

    private fun inlineValue(
        arg: String,
        prefix: String,
        err: PrintStream,
    ): String? {
        val value = arg.removePrefix(prefix).trim()
        if (value.isEmpty()) {
            err.println("Option '$prefix' requires a non-empty value.")
            return null
        }
        return value
    }

    private fun parseSinceOption(
        raw: String,
        err: PrintStream,
    ): Long? {
        val parsed =
            raw.toLongOrNull()?.takeIf { it > 0L }
                ?: Either.catch { Instant.parse(raw).toEpochMilli() }.getOrNull()?.takeIf { it > 0L }
        if (parsed == null) {
            err.println("Invalid --since value '$raw'. Expected ISO-8601 timestamp (e.g. 2025-01-01T00:00:00Z) or epoch ms.")
            return null
        }
        return parsed
    }

    private fun parseMappingOption(
        raw: String,
        err: PrintStream,
    ): TracearrServerMappingRequest? {
        val eqIdx = raw.indexOf('=')
        if (eqIdx <= 0 || eqIdx == raw.lastIndex) {
            err.println("Invalid --map '$raw'. Expected <tracearrServerId>=<miruServerId|placeholder>.")
            return null
        }
        val sourceId = raw.substring(0, eqIdx).trim()
        val target = raw.substring(eqIdx + 1).trim()
        if (sourceId.isEmpty() || target.isEmpty()) {
            err.println("Invalid --map '$raw'. Expected <tracearrServerId>=<miruServerId|placeholder>.")
            return null
        }
        return if (target.equals(PLACEHOLDER_TARGET, ignoreCase = true)) {
            TracearrServerMappingRequest(
                tracearrServerId = sourceId,
                targetMode = TracearrServerTargetMode.CREATE_PLACEHOLDER,
                miruServerId = null,
            )
        } else {
            TracearrServerMappingRequest(
                tracearrServerId = sourceId,
                targetMode = TracearrServerTargetMode.EXISTING_SERVER,
                miruServerId = target,
            )
        }
    }

    private fun printSummary(
        report: TracearrImportReport,
        out: PrintStream,
    ) {
        val modeLabel = if (report.dryRun) "DRY-RUN" else "IMPORT"
        out.println("Tracearr $modeLabel complete:")
        report.tracearrVersion?.let { out.println("  tracearrVersion:                $it") }
        out.println("  serversImported:                ${report.servers.size}")
        out.println("  usersDiscovered:                ${report.usersDiscovered}")
        out.println("  usersUpserted:                  ${report.usersUpserted}")
        out.println("  historyRowsRead:                ${report.historyRowsRead}")
        out.println("  historyImported:                ${report.historyImported}")
        out.println("  historyUpgraded:                ${report.historyUpgraded}")
        out.println("  historySkippedDuplicate:        ${report.historySkippedDuplicate}")
        out.println("  historySkippedSemantic:         ${report.historySkippedSemanticDuplicate}")
        out.println("  historySkippedUnsupportedMedia: ${report.historySkippedUnsupportedMedia}")
        out.println("  historySkippedActive:           ${report.historySkippedActive}")
        out.println("  malformedRows:                  ${report.malformedRows}")
        for (srv in report.servers) {
            val placeholderSuffix = if (srv.createdPlaceholder) " (placeholder)" else ""
            out.println(
                "  - ${srv.tracearrServerName} [${srv.serverType}] -> ${srv.miruServerId}$placeholderSuffix: " +
                    "imported=${srv.historyImported}, upgraded=${srv.historyUpgraded}, " +
                    "duplicates=${srv.historySkippedDuplicate}, semanticDup=${srv.historySkippedSemanticDuplicate}, " +
                    "unsupported=${srv.historySkippedUnsupportedMedia}, active=${srv.historySkippedActive}, " +
                    "malformed=${srv.malformedRows}",
            )
        }
        if (report.warnings.isNotEmpty()) {
            out.println("  warnings (${report.warnings.size}):")
            report.warnings.forEach { warning ->
                out.println("    - $warning")
            }
        }
    }

}

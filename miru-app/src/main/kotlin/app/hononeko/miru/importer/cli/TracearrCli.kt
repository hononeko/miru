package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.InspectTracearrResponse
import app.hononeko.miru.importer.port.TracearrImportReport
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import app.hononeko.miru.importer.tracearr.TracearrDataSourceFactory
import app.hononeko.miru.importer.tracearr.TracearrImportOptions
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.importer.tracearr.TracearrPublicApiClient
import arrow.core.Either
import kotlinx.coroutines.runBlocking
import java.io.PrintStream

private const val PLACEHOLDER_TARGET = "placeholder"
private const val DEFAULT_TOKEN_ENV_VAR = "TRACEARR_API_TOKEN"
private const val TRACEARR_SUMMARY_LABEL_WIDTH = 32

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

        return ImportCliBootstrap.withDatabase(env = env, hocon = hocon, err = err) { ctx ->
            val importer =
                TracearrImporterService(
                    dataSourceFactory = dataSourceFactory,
                    importPort = ctx.createImportPort(includeAuthAccounts = true),
                    defaultWatchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                )

            if (parsed.listServers) {
                return@withDatabase runInspectCommand(importer, parsed.baseUrl, resolvedToken, out, err)
            }

            val effectiveMappings =
                resolveMappings(importer, parsed, resolvedToken, err)
                    ?: return@withDatabase 1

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
                                watchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { ImportCliBootstrap.failOperation("Tracearr import failed", it, err) },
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
            ifLeft = { ImportCliBootstrap.failOperation("Tracearr inspect failed", it, err) },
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
        val scanner = CliArgScanner(args, USAGE, err)

        while (scanner.hasNext()) {
            val arg = scanner.peek()
            when {
                scanner.isHelpFlag(arg) -> return ParsedCliArgs(help = true)
                scanner.consumeFlag("--list-servers") { listServers = true } -> Unit
                scanner.consumeFlag("--auto-map") { autoMap = true } -> Unit
                scanner.consumeFlag("--dry-run") { dryRun = true } -> Unit
                scanner.consumeFlag("--no-upgrade-sparse") { upgradeSparsePlays = false } -> Unit
                scanner.consumeFlag("--no-semantic-dedup") { deduplicateExistingPlays = false } -> Unit
                scanner.consumeValue("--url") { baseUrl = it } -> Unit
                scanner.consumeValue("--token") { token = it } -> Unit
                scanner.consumeValue("--token-env") { tokenEnvVar = it } -> Unit
                scanner.consumeParsedValue("--since") { raw ->
                    ImportCliBootstrap.parseTimestampOption(raw, "--since", err)?.also { sinceMs = it } != null
                } -> Unit
                scanner.consumeParsedValue("--map") { raw ->
                    parseMappingOption(raw, err)?.also { mappings += it } != null
                } -> Unit
                else -> return scanner.failUnknownOption(arg)
            }
            if (scanner.failed) return null
        }

        if (baseUrl.isNullOrBlank()) {
            return scanner.fail("Missing required --url <baseUrl> option.", includeUsage = true)
        }

        return ParsedCliArgs(
            baseUrl = baseUrl,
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
        val fields =
            buildList {
                report.tracearrVersion?.let { add("tracearrVersion:" to it) }
                add("serversImported:" to report.servers.size)
                add("usersDiscovered:" to report.usersDiscovered)
                add("usersUpserted:" to report.usersUpserted)
                add("historyRowsRead:" to report.historyRowsRead)
                add("historyImported:" to report.historyImported)
                add("historyUpgraded:" to report.historyUpgraded)
                add("historySkippedDuplicate:" to report.historySkippedDuplicate)
                add("historySkippedSemantic:" to report.historySkippedSemanticDuplicate)
                add("historySkippedUnsupportedMedia:" to report.historySkippedUnsupportedMedia)
                add("historySkippedActive:" to report.historySkippedActive)
                add("malformedRows:" to report.malformedRows)
            }
        ImportCliBootstrap.printAlignedFields(out = out, labelWidth = TRACEARR_SUMMARY_LABEL_WIDTH, fields = fields)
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
        ImportCliBootstrap.printWarnings(report.warnings, out)
    }
}

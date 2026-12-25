package app.hononeko.miru.importer

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.loadEnabledMediaFeatures
import app.hononeko.miru.importer.core.createCanonicalHistoryImportPort
import app.hononeko.miru.persistence.DatabaseFactory
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path

/**
 * CLI entrypoint for importing historical data (`miru import tautulli --file <path> [--dry-run] [--server-id <id>]`).
 */
object TautulliCli {
    private const val USAGE =
        "Usage: import tautulli --file <path> [--dry-run] [--server-id <id>] [--no-upgrade-sparse] [--no-semantic-dedup]"

    private data class ParsedCliArgs(
        val filePath: String,
        val dryRun: Boolean,
        val serverId: String?,
        val upgradeSparsePlays: Boolean = true,
        val deduplicateExistingPlays: Boolean = true,
    )

    fun run(
        args: List<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = ConfigSource.fromClasspathResource(),
    ): Int {
        if (args.isEmpty()) {
            err.println(USAGE)
            return 1
        }
        val subcommand = args.first().trim().lowercase()
        if (subcommand in setOf("--help", "-h", "help")) {
            out.println(USAGE)
            return 0
        }
        if (subcommand != "tautulli") {
            err.println("Unsupported import source '${args.first()}'. Expected 'tautulli'.")
            err.println(USAGE)
            return 1
        }

        val parsed = parseArgs(args.drop(1), err) ?: return 1
        if (parsed.filePath.isEmpty()) {
            out.println(USAGE)
            return 0
        }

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
                TautulliImporterService(
                    importPort =
                        createCanonicalHistoryImportPort(
                            handle = handle,
                            includeAuthAccounts = true,
                            featurePolicy = featurePolicy,
                        ),
                    defaultWatchedThresholdPercent = config.session.watchedThresholdPercent,
                )

            val reportResult =
                runBlocking {
                    importer.import(
                        file = Path.of(parsed.filePath),
                        options =
                            TautulliImportOptions(
                                dryRun = parsed.dryRun,
                                serverId = parsed.serverId,
                                watchedThresholdPercent = config.session.watchedThresholdPercent,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { error ->
                    err.println("Tautulli import failed: ${error.message}")
                    1
                },
                ifRight = { report ->
                    printSummary(report, out)
                    0
                },
            )
        }
    }

    private fun parseArgs(
        args: List<String>,
        err: PrintStream,
    ): ParsedCliArgs? {
        var filePath: String? = null
        var dryRun = false
        var serverId: String? = null
        var upgradeSparsePlays = true
        var deduplicateExistingPlays = true
        var index = 0

        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "--help" || arg == "-h" -> return ParsedCliArgs(filePath = "", dryRun = false, serverId = null)
                arg == "--dry-run" -> dryRun = true
                arg == "--no-upgrade-sparse" -> upgradeSparsePlays = false
                arg == "--no-semantic-dedup" -> deduplicateExistingPlays = false
                arg == "-f" || arg == "--file" -> {
                    val value = args.getOrNull(index + 1)
                    if (value.isNullOrBlank()) {
                        err.println("Option '$arg' requires a file path.")
                        return null
                    }
                    filePath = value
                    index++
                }
                arg.startsWith("--file=") -> {
                    val value = arg.removePrefix("--file=").trim()
                    if (value.isEmpty()) {
                        err.println("Option '--file=' requires a non-empty file path.")
                        return null
                    }
                    filePath = value
                }
                arg == "--server-id" -> {
                    val value = args.getOrNull(index + 1)
                    if (value.isNullOrBlank()) {
                        err.println("Option '--server-id' requires a server ID.")
                        return null
                    }
                    serverId = value.trim()
                    index++
                }
                arg.startsWith("--server-id=") -> {
                    val value = arg.removePrefix("--server-id=").trim()
                    if (value.isEmpty()) {
                        err.println("Option '--server-id=' requires a non-empty server ID.")
                        return null
                    }
                    serverId = value
                }
                else -> {
                    err.println("Unknown option '$arg'.")
                    err.println(USAGE)
                    return null
                }
            }
            index++
        }

        if (filePath.isNullOrBlank()) {
            err.println("Missing required --file <path> option.")
            err.println(USAGE)
            return null
        }

        return ParsedCliArgs(
            filePath = filePath,
            dryRun = dryRun,
            serverId = serverId,
            upgradeSparsePlays = upgradeSparsePlays,
            deduplicateExistingPlays = deduplicateExistingPlays,
        )
    }

    private fun printSummary(
        report: TautulliImportReport,
        out: PrintStream,
    ) {
        val modeLabel = if (report.dryRun) "DRY-RUN" else "IMPORT"
        out.println("Tautulli $modeLabel complete:")
        out.println("  serverId:                ${report.serverId}")
        out.println("  usersDiscovered:         ${report.usersDiscovered}")
        out.println("  usersUpserted:           ${report.usersUpserted}")
        out.println("  historyRowsRead:         ${report.historyRowsRead}")
        out.println("  historyImported:         ${report.historyImported}")
        out.println("  historyUpgraded:         ${report.historyUpgraded}")
        out.println("  historySkippedDuplicate: ${report.historySkippedDuplicate}")
        out.println("  historySkippedSemantic:  ${report.historySkippedSemanticDuplicate}")
        out.println("  malformedRows:           ${report.malformedRows}")
        if (report.warnings.isNotEmpty()) {
            out.println("  warnings (${report.warnings.size}):")
            report.warnings.forEach { warning ->
                out.println("    - $warning")
            }
        }
    }

}

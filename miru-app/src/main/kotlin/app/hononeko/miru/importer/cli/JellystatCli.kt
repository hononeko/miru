package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.jellystat.JellystatImporterService
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.importer.port.JellystatImportReport
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path

private const val JELLYSTAT_SUMMARY_LABEL_WIDTH = 28

/**
 * CLI entrypoint for importing playback history from a Jellystat backup
 * (`miru import jellystat --file <backup.jsonl|json[.gz]> --server <id> [--dry-run]`).
 */
object JellystatCli {
    private const val USAGE =
        "Usage: import jellystat --file <path> [--server <id>|--server-id <id>] [--dry-run] " +
            "[--no-upgrade-sparse] [--no-semantic-dedup]"

    private data class ParsedCliArgs(
        val help: Boolean = false,
        val filePath: String = "",
        val dryRun: Boolean = false,
        val serverId: String? = null,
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
        val parsed = parseArgs(args, err) ?: return 1
        if (parsed.help) {
            out.println(USAGE)
            return 0
        }

        return ImportCliBootstrap.withDatabase(env = env, hocon = hocon, err = err) { ctx ->
            val importer =
                JellystatImporterService(
                    importPort = ctx.createImportPort(includeAuthAccounts = true),
                    defaultWatchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                    defaultMinPlayDurationSeconds = ctx.config.session.minPlayDurationSeconds,
                )

            val reportResult =
                runBlocking {
                    importer.import(
                        file = Path.of(parsed.filePath),
                        options =
                            JellystatImportOptions(
                                dryRun = parsed.dryRun,
                                serverId = parsed.serverId,
                                watchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                                minPlayDurationSeconds = ctx.config.session.minPlayDurationSeconds,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { ImportCliBootstrap.failOperation("Jellystat import failed", it, err) },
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
        val scanner = CliArgScanner(args, USAGE, err)

        while (scanner.hasNext()) {
            val arg = scanner.peek()
            when {
                scanner.isHelpFlag(arg) -> return ParsedCliArgs(help = true)
                scanner.consumeFlag("--dry-run") { dryRun = true } -> Unit
                scanner.consumeFlag("--no-upgrade-sparse") { upgradeSparsePlays = false } -> Unit
                scanner.consumeFlag("--no-semantic-dedup") { deduplicateExistingPlays = false } -> Unit
                scanner.consumeValue("--file", shortFlag = "-f", valueDescription = "a file path") { filePath = it } -> Unit
                scanner.consumeValue("--server", valueDescription = "a server ID") { serverId = it } -> Unit
                scanner.consumeValue("--server-id", valueDescription = "a server ID") { serverId = it } -> Unit
                else -> return scanner.failUnknownOption(arg)
            }
            if (scanner.failed) return null
        }

        if (filePath.isNullOrBlank()) {
            return scanner.fail("Missing required --file <path> option.", includeUsage = true)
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
        report: JellystatImportReport,
        out: PrintStream,
    ) {
        val modeLabel = if (report.dryRun) "DRY-RUN" else "IMPORT"
        out.println("Jellystat $modeLabel complete:")
        ImportCliBootstrap.printAlignedFields(
            out = out,
            labelWidth = JELLYSTAT_SUMMARY_LABEL_WIDTH,
            fields =
                listOf(
                    "format:" to report.detectedFormat,
                    "serverId:" to report.serverId,
                    "usersDiscovered:" to report.usersDiscovered,
                    "usersUpserted:" to report.usersUpserted,
                    "historyRowsRead:" to report.historyRowsRead,
                    "historyImported:" to report.historyImported,
                    "historyUpgraded:" to report.historyUpgraded,
                    "historySkippedDuplicate:" to report.historySkippedDuplicate,
                    "historySkippedSemantic:" to report.historySkippedSemanticDuplicate,
                    "historySkippedShort:" to report.historySkippedShort,
                    "historySkippedUnsupported:" to report.historySkippedUnsupportedMedia,
                    "malformedRows:" to report.malformedRows,
                ),
        )
        ImportCliBootstrap.printWarnings(report.warnings, out)
    }
}

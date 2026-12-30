package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImporterService
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_TIMEZONE
import app.hononeko.miru.importer.port.PlaybackReportingImportOptions
import app.hononeko.miru.importer.port.PlaybackReportingImportReport
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path

private const val PLAYBACK_REPORTING_SUMMARY_LABEL_WIDTH = 27

/**
 * CLI entrypoint for importing Jellyfin Playback Reporting Plugin SQLite or TSV backups
 * (`miru import playback-reporting --file <path> --server <id> [--timezone <IANA>] [--dry-run]`).
 */
object PlaybackReportingCli {
    private const val USAGE =
        "Usage: import playback-reporting --file <playback_reporting.db|backup.tsv[.gz]> --server <id> " +
            "[--timezone <IANA>] [--dry-run] [--no-upgrade-sparse] [--no-semantic-dedup]"

    private data class ParsedCliArgs(
        val help: Boolean = false,
        val filePath: String = "",
        val serverId: String? = null,
        val timezone: String = DEFAULT_PLAYBACK_REPORTING_TIMEZONE,
        val dryRun: Boolean = false,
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
                PlaybackReportingImporterService(
                    importPort = ctx.createImportPort(includeAuthAccounts = true),
                    defaultMinPlayDurationSeconds = ctx.config.session.minPlayDurationSeconds,
                )

            val reportResult =
                runBlocking {
                    importer.import(
                        file = Path.of(parsed.filePath),
                        options =
                            PlaybackReportingImportOptions(
                                dryRun = parsed.dryRun,
                                serverId = parsed.serverId,
                                sourceTimezone = parsed.timezone,
                                watchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { ImportCliBootstrap.failOperation("Playback Reporting import failed", it, err) },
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
        var serverId: String? = null
        var timezone = DEFAULT_PLAYBACK_REPORTING_TIMEZONE
        var dryRun = false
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
                scanner.consumeValue("--timezone", valueDescription = "an IANA timezone") { timezone = it } -> Unit
                else -> return scanner.failUnknownOption(arg)
            }
            if (scanner.failed) return null
        }

        if (filePath.isNullOrBlank()) {
            return scanner.fail("Missing required --file <path> option.", includeUsage = true)
        }

        return ParsedCliArgs(
            filePath = filePath,
            serverId = serverId,
            timezone = timezone,
            dryRun = dryRun,
            upgradeSparsePlays = upgradeSparsePlays,
            deduplicateExistingPlays = deduplicateExistingPlays,
        )
    }

    private fun printSummary(
        report: PlaybackReportingImportReport,
        out: PrintStream,
    ) {
        val modeLabel = if (report.dryRun) "DRY-RUN" else "IMPORT"
        out.println("Playback Reporting $modeLabel complete:")
        ImportCliBootstrap.printAlignedFields(
            out = out,
            labelWidth = PLAYBACK_REPORTING_SUMMARY_LABEL_WIDTH,
            fields =
                listOf(
                    "serverId:" to report.serverId,
                    "format:" to report.format,
                    "sourceTimezone:" to report.sourceTimezone,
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

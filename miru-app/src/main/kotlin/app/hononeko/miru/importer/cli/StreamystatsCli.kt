package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.port.StreamystatsImportOptions
import app.hononeko.miru.importer.port.StreamystatsImportReport
import app.hononeko.miru.importer.streamystats.StreamystatsImporterService
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path

private const val STREAMYSTATS_SUMMARY_LABEL_WIDTH = 28

/**
 * CLI entrypoint for importing Streamystats `/api/export/[serverId]` JSON (or `.json.gz`) backups:
 * `miru import streamystats --file <backup.json[.gz]> --server <id> [--include-inferred] [--dry-run]`.
 */
object StreamystatsCli {
    private const val USAGE =
        "Usage: import streamystats --file <path> [--server <id>] [--include-inferred] [--dry-run] " +
            "[--no-upgrade-sparse] [--no-semantic-dedup]"

    private data class ParsedCliArgs(
        val help: Boolean = false,
        val filePath: String = "",
        val serverId: String? = null,
        val includeInferred: Boolean = false,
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
                StreamystatsImporterService(
                    importPort = ctx.createImportPort(includeAuthAccounts = true),
                    defaultWatchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                    defaultMinPlayDurationSeconds = ctx.config.session.minPlayDurationSeconds,
                )

            val reportResult =
                runBlocking {
                    importer.import(
                        file = Path.of(parsed.filePath),
                        options =
                            StreamystatsImportOptions(
                                dryRun = parsed.dryRun,
                                serverId = parsed.serverId,
                                includeInferred = parsed.includeInferred,
                                watchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { ImportCliBootstrap.failOperation("Streamystats import failed", it, err) },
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
        var includeInferred = false
        var dryRun = false
        var upgradeSparsePlays = true
        var deduplicateExistingPlays = true
        val scanner = CliArgScanner(args, USAGE, err)

        while (scanner.hasNext()) {
            val arg = scanner.peek()
            when {
                scanner.isHelpFlag(arg) -> return ParsedCliArgs(help = true)
                scanner.consumeFlag("--include-inferred") { includeInferred = true } -> Unit
                scanner.consumeFlag("--dry-run") { dryRun = true } -> Unit
                scanner.consumeFlag("--no-upgrade-sparse") { upgradeSparsePlays = false } -> Unit
                scanner.consumeFlag("--no-semantic-dedup") { deduplicateExistingPlays = false } -> Unit
                scanner.consumeValue("--file", shortFlag = "-f", valueDescription = "a file path") { filePath = it } -> Unit
                scanner.consumeValue("--server", shortFlag = "-s", valueDescription = "a server ID") { serverId = it } -> Unit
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
            serverId = serverId,
            includeInferred = includeInferred,
            dryRun = dryRun,
            upgradeSparsePlays = upgradeSparsePlays,
            deduplicateExistingPlays = deduplicateExistingPlays,
        )
    }

    private fun printSummary(
        report: StreamystatsImportReport,
        out: PrintStream,
    ) {
        val modeLabel = if (report.dryRun) "DRY-RUN" else "IMPORT"
        out.println("Streamystats $modeLabel complete:")
        ImportCliBootstrap.printAlignedFields(
            out = out,
            labelWidth = STREAMYSTATS_SUMMARY_LABEL_WIDTH,
            fields =
                listOf(
                    "serverId:" to report.serverId,
                    "jellyfinSystemId:" to (report.jellyfinSystemId ?: "<none>"),
                    "usersDiscovered:" to report.usersDiscovered,
                    "usersUpserted:" to report.usersUpserted,
                    "retiredMergedUsersCount:" to report.retiredMergedUsersCount,
                    "historyRowsRead:" to report.historyRowsRead,
                    "historyImported:" to report.historyImported,
                    "historyUpgraded:" to report.historyUpgraded,
                    "historySkippedDuplicate:" to report.historySkippedDuplicate,
                    "historySkippedSemantic:" to report.historySkippedSemanticDuplicate,
                    "historySkippedShort:" to report.historySkippedShort,
                    "historySkippedUnsupported:" to report.historySkippedUnsupportedMedia,
                    "inferredPlaysCount:" to report.inferredPlaysCount,
                    "inferredPlaysSkipped:" to report.inferredPlaysSkipped,
                    "inferredPlaysEmitted:" to report.inferredPlaysEmitted,
                    "activeZeroDurationSkipped:" to report.activeZeroDurationSkipped,
                    "malformedRows:" to report.malformedRows,
                ),
        )
        ImportCliBootstrap.printWarnings(report.warnings, out)
    }
}

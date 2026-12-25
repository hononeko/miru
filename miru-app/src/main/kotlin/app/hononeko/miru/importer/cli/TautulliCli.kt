package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.port.TautulliImportReport
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path

private const val TAUTULLI_SUMMARY_LABEL_WIDTH = 25

/**
 * CLI entrypoint for importing historical data (`miru import tautulli --file <path> [--dry-run] [--server-id <id>]`).
 */
object TautulliCli {
    private const val USAGE =
        "Usage: import tautulli --file <path> [--dry-run] [--server-id <id>] [--no-upgrade-sparse] [--no-semantic-dedup]"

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
        if (parsed.help) {
            out.println(USAGE)
            return 0
        }

        return ImportCliBootstrap.withDatabase(env = env, hocon = hocon, err = err) { ctx ->
            val importer =
                TautulliImporterService(
                    importPort = ctx.createImportPort(includeAuthAccounts = true),
                    defaultWatchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                )

            val reportResult =
                runBlocking {
                    importer.import(
                        file = Path.of(parsed.filePath),
                        options =
                            TautulliImportOptions(
                                dryRun = parsed.dryRun,
                                serverId = parsed.serverId,
                                watchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                                upgradeSparsePlays = parsed.upgradeSparsePlays,
                                deduplicateExistingPlays = parsed.deduplicateExistingPlays,
                            ),
                    )
                }

            reportResult.fold(
                ifLeft = { ImportCliBootstrap.failOperation("Tautulli import failed", it, err) },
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
        report: TautulliImportReport,
        out: PrintStream,
    ) {
        val modeLabel = if (report.dryRun) "DRY-RUN" else "IMPORT"
        out.println("Tautulli $modeLabel complete:")
        ImportCliBootstrap.printAlignedFields(
            out = out,
            labelWidth = TAUTULLI_SUMMARY_LABEL_WIDTH,
            fields =
                listOf(
                    "serverId:" to report.serverId,
                    "usersDiscovered:" to report.usersDiscovered,
                    "usersUpserted:" to report.usersUpserted,
                    "historyRowsRead:" to report.historyRowsRead,
                    "historyImported:" to report.historyImported,
                    "historyUpgraded:" to report.historyUpgraded,
                    "historySkippedDuplicate:" to report.historySkippedDuplicate,
                    "historySkippedSemantic:" to report.historySkippedSemanticDuplicate,
                    "malformedRows:" to report.malformedRows,
                ),
        )
        ImportCliBootstrap.printWarnings(report.warnings, out)
    }
}

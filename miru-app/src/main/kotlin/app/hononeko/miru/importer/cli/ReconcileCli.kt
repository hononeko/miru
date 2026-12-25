package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.importer.port.DEFAULT_RECONCILE_TOLERANCE_SECONDS
import app.hononeko.miru.importer.port.MAX_RECONCILE_PAIRS_LIMIT
import app.hononeko.miru.importer.port.MAX_RECONCILE_TOLERANCE_SECONDS
import app.hononeko.miru.importer.port.MIN_RECONCILE_TOLERANCE_SECONDS
import app.hononeko.miru.importer.port.ReconcilePairsPageResponse
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationService
import app.hononeko.miru.importer.reconcile.ReconcilePreviewSnapshot
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.util.UUID

private const val DEFAULT_CLI_PREVIEW_LIMIT = 20
private const val RECONCILE_PREVIEW_LABEL_WIDTH = 26
private const val RECONCILE_APPLY_LABEL_WIDTH = 25

/**
 * CLI subcommand for post-hoc duplicate history reconciliation (ADR-005):
 * `miru import reconcile [--include-same-server] [--prefer-server <id|slug>] [--server <id|slug>]...`
 * `[--user <id>]... [--since <ISO-8601|ms>] [--until <ISO-8601|ms>] [--tolerance-seconds <N>] [--limit <N>] [--apply]`.
 */
object ReconcileCli {
    private const val USAGE =
        "Usage: import reconcile [--include-same-server] [--prefer-server <id|slug>] [--server <id|slug>]... " +
            "[--user <id>]... [--since <ISO-8601|ms>] [--until <ISO-8601|ms>] [--tolerance-seconds <N>] " +
            "[--limit <N>] [--apply]"

    private data class ParsedArgs(
        val help: Boolean = false,
        val includeSameServer: Boolean = false,
        val preferredServerId: String? = null,
        val serverIds: List<String> = emptyList(),
        val userIds: List<String> = emptyList(),
        val sinceMs: Long? = null,
        val untilMs: Long? = null,
        val toleranceSeconds: Int = DEFAULT_RECONCILE_TOLERANCE_SECONDS,
        val previewLimit: Int = DEFAULT_CLI_PREVIEW_LIMIT,
        val apply: Boolean = false,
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

        return ImportCliBootstrap.withDatabase(env = env, hocon = hocon, err = err, loadMediaFeatures = false) { ctx ->
            val handle = ctx.dbHandle
            val onReconciled =
                createPostImportInvalidator(
                    wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(handle),
                    personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(handle),
                    onHistoryOptimized = {
                        handle.optimizeQueryPlanner().fold(ifLeft = {}, ifRight = {})
                    },
                )
            val service =
                DuplicateReconciliationService(
                    historyReadRepository = ExposedHistoryReadRepository(handle),
                    playbackWriteRepository = ExposedPlaybackWriteRepository(handle),
                    mediaServerRepository = ExposedMediaServerRepository(handle),
                    userRepository = ExposedUserRepository(handle),
                    authAccountRepository = ExposedAuthAccountRepository(handle),
                    onHistoryReconciled = onReconciled,
                )

            val request =
                StartReconcilePreviewRequest(
                    includeSameServer = parsed.includeSameServer,
                    preferredServerId = parsed.preferredServerId,
                    serverIds = parsed.serverIds.takeIf { it.isNotEmpty() },
                    userIds = parsed.userIds.takeIf { it.isNotEmpty() },
                    sinceMs = parsed.sinceMs,
                    untilMs = parsed.untilMs,
                    toleranceSeconds = parsed.toleranceSeconds,
                )

            val snapshot =
                runBlocking { service.scanDuplicates(previewId = "cli-${UUID.randomUUID()}", request = request) }.fold(
                    ifLeft = { return@withDatabase ImportCliBootstrap.failOperation("Duplicate reconciliation scan failed", it, err) },
                    ifRight = { it },
                )

            val page =
                runBlocking { service.hydratePairsPage(snapshot, offset = 0, limit = parsed.previewLimit) }.fold(
                    ifLeft = { return@withDatabase ImportCliBootstrap.failOperation("Failed to hydrate duplicate pairs", it, err) },
                    ifRight = { it },
                )

            printPreview(snapshot, page, out)

            if (!parsed.apply) {
                if (snapshot.summary.playsToRemoveCount > 0) {
                    out.println("Dry-run only. Re-run with --apply to remove ${snapshot.summary.playsToRemoveCount} duplicate play(s).")
                }
                return@withDatabase 0
            }

            if (snapshot.clusters.isEmpty()) {
                out.println("No duplicate plays to remove.")
                return@withDatabase 0
            }

            val report =
                runBlocking {
                    service.applyClusters(
                        snapshot = snapshot,
                        excludedClusterIds = emptySet(),
                        actorAccountId = "cli",
                        actorUsername = "cli",
                    )
                }.fold(
                    ifLeft = { return@withDatabase ImportCliBootstrap.failOperation("Duplicate reconciliation apply failed", it, err) },
                    ifRight = { it },
                )

            out.println("Duplicate reconciliation APPLIED:")
            ImportCliBootstrap.printAlignedFields(
                out = out,
                labelWidth = RECONCILE_APPLY_LABEL_WIDTH,
                fields =
                    listOf(
                        "clustersApplied:" to report.clustersApplied,
                        "playsRemoved:" to report.playsRemoved,
                        "playsSkipped:" to report.playsSkipped,
                        "watchDurationSecRemoved:" to report.watchDurationSecRemoved,
                    ),
            )
            0
        }
    }

    private fun parseArgs(
        args: List<String>,
        err: PrintStream,
    ): ParsedArgs? {
        var includeSameServer = false
        var preferredServerId: String? = null
        val serverIds = mutableListOf<String>()
        val userIds = mutableListOf<String>()
        var sinceMs: Long? = null
        var untilMs: Long? = null
        var toleranceSeconds = DEFAULT_RECONCILE_TOLERANCE_SECONDS
        var previewLimit = DEFAULT_CLI_PREVIEW_LIMIT
        var apply = false
        val scanner = CliArgScanner(args, USAGE, err)

        while (scanner.hasNext()) {
            val arg = scanner.peek()
            when {
                scanner.isHelpFlag(arg) -> return ParsedArgs(help = true)
                scanner.consumeFlag("--include-same-server") { includeSameServer = true } -> Unit
                scanner.consumeFlag("--apply") { apply = true } -> Unit
                scanner.consumeValue("--prefer-server") { preferredServerId = it } -> Unit
                scanner.consumeValue("--server") { serverIds += it } -> Unit
                scanner.consumeValue("--user") { userIds += it } -> Unit
                scanner.consumeParsedValue("--since") { raw ->
                    ImportCliBootstrap.parseTimestampOption(raw, "--since", err)?.also { sinceMs = it } != null
                } -> Unit
                scanner.consumeParsedValue("--until") { raw ->
                    ImportCliBootstrap.parseTimestampOption(raw, "--until", err)?.also { untilMs = it } != null
                } -> Unit
                scanner.consumeParsedValue("--tolerance-seconds") { raw ->
                    ImportCliBootstrap
                        .parseIntInRange(raw, "--tolerance-seconds", MIN_RECONCILE_TOLERANCE_SECONDS..MAX_RECONCILE_TOLERANCE_SECONDS, err)
                        ?.also { toleranceSeconds = it } != null
                } -> Unit
                scanner.consumeParsedValue("--limit") { raw ->
                    ImportCliBootstrap
                        .parseIntInRange(raw, "--limit", 1..MAX_RECONCILE_PAIRS_LIMIT, err)
                        ?.also { previewLimit = it } != null
                } -> Unit
                else -> return scanner.failUnknownOption(arg)
            }
            if (scanner.failed) return null
        }

        return ParsedArgs(
            includeSameServer = includeSameServer,
            preferredServerId = preferredServerId,
            serverIds = serverIds,
            userIds = userIds,
            sinceMs = sinceMs,
            untilMs = untilMs,
            toleranceSeconds = toleranceSeconds,
            previewLimit = previewLimit,
            apply = apply,
        )
    }

    private fun printPreview(
        snapshot: ReconcilePreviewSnapshot,
        page: ReconcilePairsPageResponse,
        out: PrintStream,
    ) {
        val summary = snapshot.summary
        out.println("Duplicate reconciliation preview:")
        ImportCliBootstrap.printAlignedFields(
            out = out,
            labelWidth = RECONCILE_PREVIEW_LABEL_WIDTH,
            fields =
                listOf(
                    "scannedPlays:" to summary.scannedPlays,
                    "duplicateClusters:" to summary.duplicateClusterCount,
                    "playsToRemove:" to summary.playsToRemoveCount,
                    "watchDurationSecToRemove:" to summary.watchDurationSecToRemove,
                    "ambiguousClusters:" to summary.ambiguousClusterCount,
                ),
        )
        for (srv in summary.serverBreakdown) {
            out.println("  server ${srv.serverName} [${srv.serverType}]: keep=${srv.keepCount}, remove=${srv.removeCount}")
        }
        if (page.items.isNotEmpty()) {
            out.println("Showing ${page.items.size} of ${page.total} cluster(s):")
            for (pair in page.items) {
                val k = pair.keeper
                val losersDesc =
                    pair.losers.joinToString(", ") { loser ->
                        "${loser.serverName}/${loser.provenanceTier}(score=${loser.richnessScore})"
                    }
                out.println(
                    "  - [${pair.clusterId}] ${k.username} · ${k.title}: " +
                        "KEEP ${k.serverName}/${k.provenanceTier}(score=${k.richnessScore}) | REMOVE $losersDesc",
                )
            }
        }
    }
}

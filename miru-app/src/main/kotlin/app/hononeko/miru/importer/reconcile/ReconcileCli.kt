package app.hononeko.miru.importer.reconcile

import app.hononeko.miru.analytics.persistence.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.ExposedWrappedSnapshotRepository
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import arrow.core.Either
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.time.Instant
import java.util.UUID

private const val DEFAULT_CLI_PREVIEW_LIMIT = 20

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

    @Suppress("LongMethod")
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

        val config =
            AppConfigLoader
                .loadDatabaseAndSessionConfig(env = env, hocon = hocon)
                .fold(
                    ifLeft = { error ->
                        err.println("Configuration error: ${error.message}")
                        return 1
                    },
                    ifRight = { it },
                )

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
            val onReconciled =
                createPostImportInvalidator(
                    wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(handle),
                    personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(handle),
                    onHistoryOptimized = { handle.optimizeQueryPlanner() },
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
                    ifLeft = { error ->
                        err.println("Duplicate reconciliation scan failed: ${error.message}")
                        return@use 1
                    },
                    ifRight = { it },
                )

            val page =
                runBlocking { service.hydratePairsPage(snapshot, offset = 0, limit = parsed.previewLimit) }.fold(
                    ifLeft = { error ->
                        err.println("Failed to hydrate duplicate pairs: ${error.message}")
                        return@use 1
                    },
                    ifRight = { it },
                )

            printPreview(snapshot, page, out)

            if (!parsed.apply) {
                if (snapshot.summary.playsToRemoveCount > 0) {
                    out.println("Dry-run only. Re-run with --apply to remove ${snapshot.summary.playsToRemoveCount} duplicate play(s).")
                }
                return@use 0
            }

            if (snapshot.clusters.isEmpty()) {
                out.println("No duplicate plays to remove.")
                return@use 0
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
                    ifLeft = { error ->
                        err.println("Duplicate reconciliation apply failed: ${error.message}")
                        return@use 1
                    },
                    ifRight = { it },
                )

            out.println("Duplicate reconciliation APPLIED:")
            out.println("  clustersApplied:         ${report.clustersApplied}")
            out.println("  playsRemoved:            ${report.playsRemoved}")
            out.println("  playsSkipped:            ${report.playsSkipped}")
            out.println("  watchDurationSecRemoved: ${report.watchDurationSecRemoved}")
            0
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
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

        var index = 0
        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "--help" || arg == "-h" -> return ParsedArgs(help = true)
                arg == "--include-same-server" -> includeSameServer = true
                arg == "--apply" -> apply = true
                arg == "--prefer-server" -> {
                    preferredServerId = nextValue(args, index, arg, err) ?: return null
                    index++
                }
                arg.startsWith("--prefer-server=") ->
                    preferredServerId = inlineValue(arg, "--prefer-server=", err) ?: return null
                arg == "--server" -> {
                    serverIds += nextValue(args, index, arg, err) ?: return null
                    index++
                }
                arg.startsWith("--server=") ->
                    serverIds += inlineValue(arg, "--server=", err) ?: return null
                arg == "--user" -> {
                    userIds += nextValue(args, index, arg, err) ?: return null
                    index++
                }
                arg.startsWith("--user=") ->
                    userIds += inlineValue(arg, "--user=", err) ?: return null
                arg == "--since" -> {
                    sinceMs = parseTimestamp(nextValue(args, index, arg, err) ?: return null, "--since", err) ?: return null
                    index++
                }
                arg.startsWith("--since=") ->
                    sinceMs = parseTimestamp(inlineValue(arg, "--since=", err) ?: return null, "--since", err) ?: return null
                arg == "--until" -> {
                    untilMs = parseTimestamp(nextValue(args, index, arg, err) ?: return null, "--until", err) ?: return null
                    index++
                }
                arg.startsWith("--until=") ->
                    untilMs = parseTimestamp(inlineValue(arg, "--until=", err) ?: return null, "--until", err) ?: return null
                arg == "--tolerance-seconds" -> {
                    toleranceSeconds =
                        parseIntRange(
                            nextValue(args, index, arg, err) ?: return null,
                            "--tolerance-seconds",
                            MIN_RECONCILE_TOLERANCE_SECONDS..MAX_RECONCILE_TOLERANCE_SECONDS,
                            err,
                        ) ?: return null
                    index++
                }
                arg.startsWith("--tolerance-seconds=") ->
                    toleranceSeconds =
                        parseIntRange(
                            inlineValue(arg, "--tolerance-seconds=", err) ?: return null,
                            "--tolerance-seconds",
                            MIN_RECONCILE_TOLERANCE_SECONDS..MAX_RECONCILE_TOLERANCE_SECONDS,
                            err,
                        ) ?: return null
                arg == "--limit" -> {
                    previewLimit =
                        parseIntRange(
                            nextValue(args, index, arg, err) ?: return null,
                            "--limit",
                            1..MAX_RECONCILE_PAIRS_LIMIT,
                            err,
                        ) ?: return null
                    index++
                }
                arg.startsWith("--limit=") ->
                    previewLimit =
                        parseIntRange(
                            inlineValue(arg, "--limit=", err) ?: return null,
                            "--limit",
                            1..MAX_RECONCILE_PAIRS_LIMIT,
                            err,
                        ) ?: return null
                else -> {
                    err.println("Unknown option '$arg'.")
                    err.println(USAGE)
                    return null
                }
            }
            index++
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

    private fun parseTimestamp(
        raw: String,
        flag: String,
        err: PrintStream,
    ): Long? {
        val parsed =
            raw.toLongOrNull()?.takeIf { it > 0L }
                ?: Either.catch { Instant.parse(raw).toEpochMilli() }.getOrNull()?.takeIf { it > 0L }
        if (parsed == null) {
            err.println("Invalid $flag value '$raw'. Expected ISO-8601 timestamp or epoch ms.")
            return null
        }
        return parsed
    }

    private fun parseIntRange(
        raw: String,
        flag: String,
        range: IntRange,
        err: PrintStream,
    ): Int? {
        val parsed = raw.toIntOrNull()?.takeIf { it in range }
        if (parsed == null) {
            err.println("Invalid $flag value '$raw'. Expected integer in ${range.first}..${range.last}.")
            return null
        }
        return parsed
    }

    private fun printPreview(
        snapshot: ReconcilePreviewSnapshot,
        page: ReconcilePairsPageResponse,
        out: PrintStream,
    ) {
        val summary = snapshot.summary
        out.println("Duplicate reconciliation preview:")
        out.println("  scannedPlays:             ${summary.scannedPlays}")
        out.println("  duplicateClusters:        ${summary.duplicateClusterCount}")
        out.println("  playsToRemove:            ${summary.playsToRemoveCount}")
        out.println("  watchDurationSecToRemove: ${summary.watchDurationSecToRemove}")
        out.println("  ambiguousClusters:        ${summary.ambiguousClusterCount}")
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

package app.hononeko.miru.importer.cli

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.providers.createBuiltInMediaServerProviders
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.DatabaseAndSessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.ServerHistoryImportReport
import app.hononeko.miru.importer.server.MediaServerHistoryImporterService
import app.hononeko.miru.importer.server.ServerHistoryImportOptions
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.util.Locale

private const val DEFAULT_CLI_REQUEST_TIMEOUT_SECONDS = 30
private const val DEFAULT_CLI_POLL_INTERVAL_SECONDS = 60
private const val SERVER_SUMMARY_LABEL_WIDTH = 28

/**
 * CLI subcommand for importing historical watch logs directly from a connected media server:
 * `miru import server --server <slug-or-uuid> [--since <ISO-8601>] [--user <externalUserId>] [--dry-run] [--no-cross-server-dedup]`.
 */
object ServerHistoryCli {
    private const val USAGE =
        "Usage: import server --server <slug-or-uuid> [--since <ISO-8601>] [--user <externalUserId>...] " +
            "[--min-duration <seconds>] [--dry-run] [--no-cross-server-dedup]"

    data class OpenedCliAdapter(
        val resolver: ServerAdapterResolver,
        val onClose: () -> Unit = {},
    ) : AutoCloseable {
        override fun close() = onClose()
    }

    private data class ParsedCliArgs(
        val help: Boolean = false,
        val serverRef: String = "",
        val sinceMs: Long? = null,
        val userIds: Set<String> = emptySet(),
        val minPlayDurationSeconds: Int? = null,
        val dryRun: Boolean = false,
        val deduplicateCrossServer: Boolean = true,
    )

    fun run(
        args: List<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = ConfigSource.fromClasspathResource(),
        adapterOpener: ((DatabaseAndSessionConfig, MediaServerRecord) -> Either<MiruError, OpenedCliAdapter>)? = null,
    ): Int {
        val parsed = parseArgs(args, err) ?: return 1
        if (parsed.help) {
            out.println(USAGE)
            return 0
        }

        return ImportCliBootstrap.withDatabase(env = env, hocon = hocon, err = err) { ctx ->
            val handle = ctx.dbHandle
            val mediaServerRepo = ExposedMediaServerRepository(handle)
            val serverRecord =
                runBlocking { mediaServerRepo.findByIdOrSlug(parsed.serverRef) }
                    .fold(
                        ifLeft = {
                            return@withDatabase ImportCliBootstrap.failOperation(
                                "Failed to look up media server '${parsed.serverRef}'",
                                it,
                                err,
                            )
                        },
                        ifRight = { record ->
                            if (record == null) {
                                err.println("Media server '${parsed.serverRef}' was not found in Miru's database.")
                                return@withDatabase 1
                            }
                            record
                        },
                    )

            val opener =
                adapterOpener ?: { _, rec ->
                    openDefaultAdapter(
                        env = env,
                        hocon = hocon,
                        record = rec,
                        featurePolicy = ctx.featurePolicy,
                    )
                }
            val openedAdapter =
                opener(ctx.config, serverRecord).fold(
                    ifLeft = {
                        return@withDatabase ImportCliBootstrap.failOperation(
                            "Unable to connect to media server '${serverRecord.name}'",
                            it,
                            err,
                        )
                    },
                    ifRight = { it },
                )

            openedAdapter.use { opened ->
                val importer =
                    MediaServerHistoryImporterService(
                        mediaServerRepository = mediaServerRepo,
                        adapterResolver = opened.resolver,
                        importPort = ctx.createImportPort(includeAuthAccounts = true),
                        userRepository = ExposedUserRepository(handle),
                        libraryRepository = ExposedLibraryRepository(handle),
                        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                        defaultWatchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                        defaultMinPlayDurationSeconds = ctx.config.session.minPlayDurationSeconds,
                        featurePolicy = ctx.featurePolicy,
                    )

                val result =
                    runBlocking {
                        importer.importServerHistory(
                            serverRef = serverRecord.id,
                            options =
                                ServerHistoryImportOptions(
                                    dryRun = parsed.dryRun,
                                    sinceMs = parsed.sinceMs,
                                    userIds = parsed.userIds.takeIf { it.isNotEmpty() },
                                    deduplicateCrossServer = parsed.deduplicateCrossServer,
                                    watchedThresholdPercent = ctx.config.session.watchedThresholdPercent,
                                    minPlayDurationSeconds = parsed.minPlayDurationSeconds,
                                ),
                        )
                    }

                result.fold(
                    ifLeft = { ImportCliBootstrap.failOperation("Media server history import failed", it, err) },
                    ifRight = { report ->
                        printSummary(report, out)
                        0
                    },
                )
            }
        }
    }

    private fun openDefaultAdapter(
        env: Map<String, String>,
        hocon: ConfigSource?,
        record: MediaServerRecord,
        featurePolicy: MediaFeaturePolicy,
    ): Either<MiruError, OpenedCliAdapter> =
        either {
            val normalizedType = record.serverType.trim().lowercase(Locale.ROOT)
            val requiredFeature = MediaServerProviderCatalog.requiredFeatureFor(normalizedType)
            if (requiredFeature != null && requiredFeature !in featurePolicy.enabledFeatures) {
                val envFlag = requiredFeature.envVar ?: requiredFeature.name
                raise(
                    MiruError.Conflict(
                        "Media server '${record.name}' (${record.serverType}) requires " +
                            "${requiredFeature.displayName} to be enabled (set $envFlag=true).",
                    ),
                )
            }

            val sharedHttpEngine = SharedMediaServerHttpEngine()
            val plexTvBaseUrl =
                env["PLEX_TV_BASE_URL"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: hocon?.stringOrNull("miru.plex.plexTvBaseUrl")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: hocon?.stringOrNull("miru.mediaServers.plexTvBaseUrl")?.trim()?.takeIf { it.isNotEmpty() }
            val providers: Map<String, MediaServerProvider> =
                createBuiltInMediaServerProviders(sharedHttpEngine = sharedHttpEngine, plexTvBaseUrl = plexTvBaseUrl)

            val provider =
                providers[normalizedType]
                    ?: run {
                        sharedHttpEngine.close()
                        raise(MiruError.Conflict("Unsupported media server type '${record.serverType}'"))
                    }
            if (provider.capabilities.historyExportMode == HistoryExportMode.NONE) {
                sharedHttpEngine.close()
                raise(
                    MiruError.Conflict(
                        "Media server '${record.name}' (${record.serverType}) does not support native watch-history export.",
                    ),
                )
            }

            val credentials =
                resolveCredentialsForRecord(env = env, hocon = hocon, record = record).fold(
                    ifLeft = { err ->
                        sharedHttpEngine.close()
                        raise(err)
                    },
                    ifRight = { it },
                )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val connection: OpenedServerConnection =
                try {
                    provider.openConnection(
                        config =
                            ServerInstanceConnectionConfig(
                                baseUrl = record.baseUrl,
                                credentials = credentials,
                                pollIntervalSeconds = record.pollIntervalSeconds ?: DEFAULT_CLI_POLL_INTERVAL_SECONDS,
                                websocketEnabled = false,
                                clientIdentifier = record.clientIdentifier,
                                requestTimeoutSeconds = DEFAULT_CLI_REQUEST_TIMEOUT_SECONDS,
                            ),
                        pipelineScope = scope,
                    )
                } catch (ex: Throwable) {
                    scope.cancel()
                    Either.catch { sharedHttpEngine.close() }.fold(ifLeft = {}, ifRight = {})
                    throw ex
                }
            OpenedCliAdapter(
                resolver = ServerAdapterResolver.single(connection.adapter, serverId = record.id, provider = provider),
                onClose = {
                    Either.catch { connection.onClose() }.fold(ifLeft = {}, ifRight = {})
                    scope.cancel()
                    Either.catch { sharedHttpEngine.close() }.fold(ifLeft = {}, ifRight = {})
                },
            )
        }

    private fun resolveCredentialsForRecord(
        env: Map<String, String>,
        hocon: ConfigSource?,
        record: MediaServerRecord,
    ): Either<MiruError, ServerCredentials> =
        either {
            val loadedFull = AppConfigLoader.load(env = env, hocon = hocon).getOrNull()
            val envMatch =
                loadedFull?.mediaServers?.servers?.firstOrNull { declared ->
                    declared.serverType.equals(record.serverType, ignoreCase = true) &&
                        (
                            declared.baseUrl.trimEnd('/').equals(record.baseUrl.trimEnd('/'), ignoreCase = true) ||
                                (record.slug.isNotBlank() && declared.slug.equals(record.slug, ignoreCase = true))
                        )
                }
            if (envMatch != null && envMatch.credentials.secretValue().isNotBlank()) {
                return@either envMatch.credentials
            }
            val encrypted =
                record.encryptedToken?.takeIf { it.isNotBlank() }
                    ?: raise(
                        MiruError.Conflict(
                            "Media server '${record.name}' has no stored credentials and no matching MEDIA_SERVER_* env config.",
                        ),
                    )
            val encryptionKey =
                env["MIRU_ENCRYPTION_KEY"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: loadedFull?.security?.encryptionKey
                    ?: hocon?.stringOrNull("miru.security.encryptionKey")?.trim()?.takeIf { it.isNotEmpty() }
            val decrypted =
                CredentialCrypto
                    .decrypt(
                        encrypted = encrypted,
                        encryptionKey = encryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = record.machineId,
                    ).fold(
                        ifLeft = {
                            // Fall back to legacy record.id AAD if any historical row was encrypted under id
                            CredentialCrypto
                                .decrypt(
                                    encrypted = encrypted,
                                    encryptionKey = encryptionKey,
                                    purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                                    recordId = record.id,
                                ).bind()
                        },
                        ifRight = { it },
                    )
            ServerCredentialsCodec.decode(decrypted).bind()
        }

    private fun parseArgs(
        args: List<String>,
        err: PrintStream,
    ): ParsedCliArgs? {
        var serverRef: String? = null
        var sinceMs: Long? = null
        val userIds = linkedSetOf<String>()
        var minPlayDurationSeconds: Int? = null
        var dryRun = false
        var deduplicateCrossServer = true
        val scanner = CliArgScanner(args, USAGE, err)

        while (scanner.hasNext()) {
            val arg = scanner.peek()
            when {
                scanner.isHelpFlag(arg) -> return ParsedCliArgs(help = true)
                scanner.consumeFlag("--dry-run") { dryRun = true } -> Unit
                scanner.consumeFlag("--no-cross-server-dedup") { deduplicateCrossServer = false } -> Unit
                scanner.consumeValue("--server") { serverRef = it } -> Unit
                scanner.consumeValue("--user") { userIds += it } -> Unit
                scanner.consumeParsedValue("--since") { raw ->
                    ImportCliBootstrap
                        .parseTimestampOption(raw, "--since", err, allowEpochMs = false)
                        ?.also { sinceMs = it } != null
                } -> Unit
                scanner.consumeParsedValue("--min-duration") { raw ->
                    ImportCliBootstrap
                        .parseIntInRange(
                            raw = raw,
                            flag = "--min-duration",
                            range = 0..Int.MAX_VALUE,
                            err = err,
                            expectedDescription = "a non-negative integer in seconds (0 disables filtering)",
                        )?.also { minPlayDurationSeconds = it } != null
                } -> Unit
                else -> return scanner.failUnknownOption(arg)
            }
            if (scanner.failed) return null
        }

        if (serverRef.isNullOrBlank()) {
            return scanner.fail("Missing required --server <slug-or-uuid> option.", includeUsage = true)
        }

        return ParsedCliArgs(
            serverRef = serverRef,
            sinceMs = sinceMs,
            userIds = userIds,
            minPlayDurationSeconds = minPlayDurationSeconds,
            dryRun = dryRun,
            deduplicateCrossServer = deduplicateCrossServer,
        )
    }

    private fun printSummary(
        report: ServerHistoryImportReport,
        out: PrintStream,
    ) {
        val mode = if (report.dryRun) "DRY RUN" else "IMPORT"
        out.println("Media server history $mode complete for '${report.serverName}' (${report.serverType}, ${report.historyExportMode}):")
        val fields =
            buildList {
                add("Plays read:" to report.playsRead)
                add("Plays imported:" to report.playsImported)
                add("Skipped (exact duplicate):" to report.playsSkippedExactDuplicate)
                add("Skipped (matched existing):" to report.playsSkippedSemanticDuplicate)
                if (report.playsSkippedMissingTimestamp > 0) add("Skipped (missing date):" to report.playsSkippedMissingTimestamp)
                if (report.playsSkippedExcludedLibrary > 0) add("Skipped (excluded library):" to report.playsSkippedExcludedLibrary)
                if (report.playsSkippedActiveSession > 0) add("Skipped (active stream):" to report.playsSkippedActiveSession)
                if (report.playsSkippedShort > 0) add("Skipped (short play):" to report.playsSkippedShort)
                if (report.malformedPlays > 0) add("Malformed plays:" to report.malformedPlays)
            }
        ImportCliBootstrap.printAlignedFields(out = out, labelWidth = SERVER_SUMMARY_LABEL_WIDTH, fields = fields)
        if (report.users.isNotEmpty()) {
            out.println("  Per-user summary:")
            for (user in report.users) {
                val linkTag = if (user.linkedAccountId != null) "linked" else "unlinked"
                out.println(
                    "    - ${user.username} [$linkTag]: imported=${user.playsImported}, " +
                        "exactDup=${user.playsSkippedExactDuplicate}, semanticDup=${user.playsSkippedSemanticDuplicate}",
                )
            }
        }
    }
}

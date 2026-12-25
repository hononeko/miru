package app.hononeko.miru.importer.server

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.runtime.createBuiltInMediaServerProviders
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.config.DatabaseAndSessionConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.createCanonicalHistoryImportPort
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.time.Instant
import java.util.Locale

private const val DEFAULT_CLI_REQUEST_TIMEOUT_SECONDS = 30
private const val DEFAULT_CLI_POLL_INTERVAL_SECONDS = 60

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

    @Suppress("LongMethod")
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
            val mediaServerRepo = ExposedMediaServerRepository(handle)
            val serverRecord =
                runBlocking { mediaServerRepo.findByIdOrSlug(parsed.serverRef) }
                    .fold(
                        ifLeft = { error ->
                            err.println("Failed to look up media server '${parsed.serverRef}': ${error.message}")
                            return 1
                        },
                        ifRight = { record ->
                            if (record == null) {
                                err.println("Media server '${parsed.serverRef}' was not found in Miru's database.")
                                return 1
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
                        featurePolicy = featurePolicy,
                    )
                }
            val openedAdapter =
                opener(config, serverRecord).fold(
                    ifLeft = { error ->
                        err.println("Unable to connect to media server '${serverRecord.name}': ${error.message}")
                        return 1
                    },
                    ifRight = { it },
                )

            openedAdapter.use { opened ->
                val importer =
                    MediaServerHistoryImporterService(
                        mediaServerRepository = mediaServerRepo,
                        adapterResolver = opened.resolver,
                        importPort = createCanonicalHistoryImportPort(handle, includeAuthAccounts = true),
                        userRepository = ExposedUserRepository(handle),
                        libraryRepository = ExposedLibraryRepository(handle),
                        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                        defaultWatchedThresholdPercent = config.session.watchedThresholdPercent,
                        defaultMinPlayDurationSeconds = config.session.minPlayDurationSeconds,
                        featurePolicy = featurePolicy,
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
                                    watchedThresholdPercent = config.session.watchedThresholdPercent,
                                    minPlayDurationSeconds = parsed.minPlayDurationSeconds,
                                ),
                        )
                    }

                result.fold(
                    ifLeft = { error ->
                        err.println("Media server history import failed: ${error.message}")
                        1
                    },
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
                        if (normalizedType in MediaServerProviderCatalog.ALL_SERVER_TYPES) {
                            raise(
                                MiruError.Conflict(
                                    "Media server '${record.name}' (${record.serverType}) does not support native watch-history export.",
                                ),
                            )
                        }
                        raise(MiruError.Conflict("Unsupported media server type '${record.serverType}'"))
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
                    Either.catch { sharedHttpEngine.close() }
                    throw ex
                }
            OpenedCliAdapter(
                resolver = ServerAdapterResolver.single(connection.adapter, serverId = record.id, provider = provider),
                onClose = {
                    Either.catch { connection.onClose() }
                    scope.cancel()
                    Either.catch { sharedHttpEngine.close() }
                },
            )
        }

    private fun loadEnabledMediaFeatures(
        env: Map<String, String>,
        hocon: ConfigSource?,
    ): Either<MiruError.ValidationError, Set<MiruFeature>> =
        either {
            val errors = linkedMapOf<String, String>()
            val musicEnabled =
                parseFeatureFlag(
                    envKey = "ENABLE_MUSIC",
                    hoconPath = "miru.mediaServers.features.music.enabled",
                    env = env,
                    hocon = hocon,
                    errors = errors,
                )
            val liveTvEnabled =
                parseFeatureFlag(
                    envKey = "ENABLE_LIVE_TV",
                    hoconPath = "miru.mediaServers.features.liveTv.enabled",
                    env = env,
                    hocon = hocon,
                    errors = errors,
                )
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid application configuration (${errors.size} error(s))",
                    fieldErrors = errors.toMap(),
                )
            }
            buildSet {
                if (musicEnabled) add(MiruFeature.MUSIC)
                if (liveTvEnabled) add(MiruFeature.LIVE_TV)
            }
        }

    private fun parseFeatureFlag(
        envKey: String,
        hoconPath: String,
        env: Map<String, String>,
        hocon: ConfigSource?,
        errors: MutableMap<String, String>,
    ): Boolean {
        val raw =
            env[envKey]?.takeIf { it.isNotBlank() }?.trim()
                ?: hocon?.stringOrNull(hoconPath)?.trim()?.takeIf { it.isNotBlank() }
                ?: "false"
        val parsed = raw.toBooleanStrictOrNull()
        if (parsed == null) {
            errors[envKey] = "must be 'true' or 'false'"
            return false
        }
        return parsed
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

    @Suppress("CyclomaticComplexMethod")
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
        var index = 0

        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "--help" || arg == "-h" -> return ParsedCliArgs(help = true)
                arg == "--dry-run" -> dryRun = true
                arg == "--no-cross-server-dedup" -> deduplicateCrossServer = false
                arg == "--server" -> {
                    if (index + 1 >= args.size) {
                        err.println("Missing value for --server.")
                        return null
                    }
                    serverRef = args[++index].trim()
                }

                arg.startsWith("--server=") -> serverRef = arg.substringAfter("=").trim()
                arg == "--since" -> {
                    if (index + 1 >= args.size) {
                        err.println("Missing value for --since.")
                        return null
                    }
                    sinceMs = parseSinceTimestamp(args[++index], err) ?: return null
                }

                arg.startsWith("--since=") ->
                    sinceMs = parseSinceTimestamp(arg.substringAfter("="), err) ?: return null

                arg == "--user" -> {
                    if (index + 1 >= args.size) {
                        err.println("Missing value for --user.")
                        return null
                    }
                    val value = args[++index].trim()
                    if (value.isEmpty()) {
                        err.println("Invalid --user: value must not be blank.")
                        return null
                    }
                    userIds += value
                }

                arg.startsWith("--user=") -> {
                    val value = arg.substringAfter("=").trim()
                    if (value.isEmpty()) {
                        err.println("Invalid --user: value must not be blank.")
                        return null
                    }
                    userIds += value
                }

                arg == "--min-duration" -> {
                    if (index + 1 >= args.size) {
                        err.println("Missing value for --min-duration.")
                        return null
                    }
                    minPlayDurationSeconds = parseMinDuration(args[++index], err) ?: return null
                }

                arg.startsWith("--min-duration=") ->
                    minPlayDurationSeconds = parseMinDuration(arg.substringAfter("="), err) ?: return null

                else -> {
                    err.println("Unknown option '$arg'.")
                    err.println(USAGE)
                    return null
                }
            }
            index++
        }

        if (serverRef.isNullOrBlank()) {
            err.println("Missing required --server <slug-or-uuid> option.")
            err.println(USAGE)
            return null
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

    private fun parseMinDuration(
        raw: String,
        err: PrintStream,
    ): Int? {
        val parsed = raw.trim().toIntOrNull()
        if (parsed == null || parsed < 0) {
            err.println("Invalid --min-duration '$raw': expected a non-negative integer in seconds (0 disables filtering).")
            return null
        }
        return parsed
    }

    private fun parseSinceTimestamp(
        raw: String,
        err: PrintStream,
    ): Long? {
        val trimmed = raw.trim()
        val parsed = Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
        if (parsed == null || parsed <= 0L) {
            err.println("Invalid --since timestamp '$trimmed': expected ISO-8601 UTC timestamp after 1970-01-01T00:00:00Z.")
            return null
        }
        return parsed
    }

    private fun printSummary(
        report: ServerHistoryImportReport,
        out: PrintStream,
    ) {
        val mode = if (report.dryRun) "DRY RUN" else "IMPORT"
        out.println("Media server history $mode complete for '${report.serverName}' (${report.serverType}, ${report.historyExportMode}):")
        out.println("  Plays read:                 ${report.playsRead}")
        out.println("  Plays imported:             ${report.playsImported}")
        out.println("  Skipped (exact duplicate):  ${report.playsSkippedExactDuplicate}")
        out.println("  Skipped (matched existing): ${report.playsSkippedSemanticDuplicate}")
        if (report.playsSkippedMissingTimestamp > 0) {
            out.println("  Skipped (missing date):     ${report.playsSkippedMissingTimestamp}")
        }
        if (report.playsSkippedExcludedLibrary > 0) {
            out.println("  Skipped (excluded library): ${report.playsSkippedExcludedLibrary}")
        }
        if (report.playsSkippedActiveSession > 0) {
            out.println("  Skipped (active stream):    ${report.playsSkippedActiveSession}")
        }
        if (report.playsSkippedShort > 0) {
            out.println("  Skipped (short play):       ${report.playsSkippedShort}")
        }
        if (report.malformedPlays > 0) {
            out.println("  Malformed plays:            ${report.malformedPlays}")
        }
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

package app.hononeko.miru.config

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.backup.S3EndpointUrlSafety
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.scheduler.CronExpression
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

private const val MIN_SESSION_SECRET_LENGTH = 32
private const val MAX_PORT = 65_535
private const val MAX_PERCENT = 100

private typealias ConfigLookup = (envKey: String, hoconPath: String, fallbackEnvKey: String?) -> String?

object AppConfigLoader {
    fun load(
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = null,
        supportedServerTypes: Set<String>? = null,
    ): Either<MiruError.ValidationError, AppConfig> =
        either {
            val errors = linkedMapOf<String, String>()
            val get = configLookup(env, hocon)

            val server = parseServerConfig(get, errors)
            val database = parseDatabaseConfig(get, errors)
            val security = parseSecurityConfig(get, errors)
            val mediaServers = parseMediaServersConfig(env, get, ::isValidHttpUrl, errors, supportedServerTypes)
            val session = parseSessionConfig(get, errors)
            val auth = parseAuthConfig(get, errors)
            val guardrails = parseGuardrailsConfig(get, errors)
            val tautulliCompat = parseTautulliCompatConfig(get, errors)
            val integrations = parseIntegrationsConfig(get, errors)
            val notifications = parseNotificationsConfig(get, errors)
            val requests = parseMediaRequestsConfig(get, errors)
            val issues = parseReportedIssuesConfig(get, errors)
            val metrics = parseMetricsConfig(get, errors)
            val statsCache = parseStatsCacheConfig(get, errors)
            val analytics = parseAnalyticsConfig(get, errors)
            val artworkCache = parseArtworkCacheConfig(get, errors)
            val tautulliImport = parseTautulliImportConfig(get, errors)
            val backup = parseBackupConfig(get, security, errors)
            val leaderElection = parseLeaderElectionConfig(get, database, errors)
            val updateCheck = parseUpdateCheckConfig(get, errors)
            val telemetry = parseTelemetryConfig(get, errors)
            val webPush = parseWebPushConfig(get, errors)

            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid application configuration (${errors.size} error(s))",
                    fieldErrors = errors.toMap(),
                )
            }

            AppConfig(
                server = server,
                database = database,
                session = session,
                auth = auth,
                mediaServers = mediaServers,
                security = security,
                guardrails = guardrails,
                tautulliCompat = tautulliCompat,
                integrations = integrations,
                notifications = notifications,
                requests = requests,
                issues = issues,
                metrics = metrics,
                statsCache = statsCache,
                analytics = analytics,
                artworkCache = artworkCache,
                tautulliImport = tautulliImport,
                backup = backup,
                leaderElection = leaderElection,
                updateCheck = updateCheck,
                telemetry = telemetry,
                webPush = webPush,
            )
        }

    fun loadDatabaseAndSessionConfig(
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = null,
    ): Either<MiruError.ValidationError, DatabaseAndSessionConfig> =
        either {
            val errors = linkedMapOf<String, String>()
            val get = configLookup(env, hocon)

            val database = parseDatabaseConfig(get, errors)
            val session = parseSessionConfig(get, errors)

            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid application configuration (${errors.size} error(s))",
                    fieldErrors = errors.toMap(),
                )
            }

            DatabaseAndSessionConfig(
                database = database,
                session = session,
            )
        }
}

private fun configLookup(
    env: Map<String, String>,
    hocon: ConfigSource?,
): ConfigLookup =
    { envKey, hoconPath, fallbackEnvKey ->
        val fromEnv =
            env[envKey]?.takeIf { it.isNotBlank() }
                ?: fallbackEnvKey?.let { env[it]?.takeIf { v -> v.isNotBlank() } }
        if (fromEnv != null) {
            fromEnv.trim()
        } else {
            hocon?.stringOrNull(hoconPath)?.trim()?.takeIf { it.isNotBlank() }
        }
    }

private fun parseServerConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): ServerConfig {
    val host = get("MIRU_HOST", "miru.server.host", null) ?: "0.0.0.0"
    val portRaw = get("MIRU_PORT", "miru.server.port", "PORT") ?: "8080"
    val port = portRaw.toIntOrNull()
    if (port == null || port !in 1..MAX_PORT) {
        errors["MIRU_PORT"] = "must be an integer between 1 and $MAX_PORT"
    }

    val originsRaw = get("MIRU_CORS_ALLOWED_ORIGINS", "miru.server.corsAllowedOrigins", null).orEmpty()
    val origins = parseCorsAllowedOrigins(originsRaw, errors)

    val staticWebDir = get("STATIC_WEB_DIR", "miru.server.staticWebDir", null)
    val trustProxyHeaders =
        parseBooleanFlag("MIRU_TRUST_PROXY_HEADERS", "miru.server.trustProxyHeaders", false, get, errors)
    val maxHeaderSizeBytes =
        parseBoundedInt(
            envKey = "MIRU_MAX_HEADER_SIZE_BYTES",
            hoconPath = "miru.server.maxHeaderSizeBytes",
            default = ServerConfig.DEFAULT_MAX_HEADER_SIZE_BYTES,
            min = ServerConfig.MIN_MAX_HEADER_SIZE_BYTES,
            max = ServerConfig.MAX_MAX_HEADER_SIZE_BYTES,
            get = get,
            errors = errors,
        )

    return ServerConfig(
        host = host,
        port = port ?: 8080,
        corsAllowedOrigins = origins,
        staticWebDir = staticWebDir,
        trustProxyHeaders = trustProxyHeaders,
        maxHeaderSizeBytes = maxHeaderSizeBytes,
    )
}

private fun parseDatabaseConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): DatabaseConfig {
    val engine = (get("DB_ENGINE", "miru.database.engine", null) ?: "sqlite").lowercase()
    val slowQueryMs =
        parseBoundedInt(
            envKey = "DB_SLOW_QUERY_MS",
            hoconPath = "miru.database.slowQueryMs",
            default = DatabaseConfig.DEFAULT_SLOW_QUERY_MS.toInt(),
            min = DatabaseConfig.MIN_SLOW_QUERY_MS,
            max = DatabaseConfig.MAX_SLOW_QUERY_MS,
            get = get,
            errors = errors,
        ).toLong()
    return when (engine) {
        "sqlite" -> parseSqliteDatabaseConfig(get, slowQueryMs, errors)
        "postgres", "postgresql" -> parsePostgresDatabaseConfig(get, slowQueryMs, errors)
        else -> {
            errors["DB_ENGINE"] = "must be 'sqlite' or 'postgres', got '$engine'"
            DatabaseConfig.Sqlite(path = "./data/miru.db")
        }
    }
}

private fun parseSqliteDatabaseConfig(
    get: ConfigLookup,
    slowQueryMs: Long,
    errors: MutableMap<String, String>,
): DatabaseConfig.Sqlite {
    val path = get("SQLITE_PATH", "miru.database.sqlite.path", null) ?: "./data/miru.db"
    val readPoolRaw =
        get("SQLITE_READ_POOL_SIZE", "miru.database.sqlite.readPoolSize", null)
            ?: DatabaseConfig.Sqlite.DEFAULT_READ_POOL_SIZE.toString()
    val readPoolSize = readPoolRaw.toIntOrNull()
    validateSqlitePath(path)?.let { errors["SQLITE_PATH"] = it }
    if (readPoolSize == null || readPoolSize < 1) {
        errors["SQLITE_READ_POOL_SIZE"] = "must be an integer >= 1"
    }
    return DatabaseConfig.Sqlite(
        path = path,
        readPoolSize = readPoolSize ?: DatabaseConfig.Sqlite.DEFAULT_READ_POOL_SIZE,
        slowQueryMs = slowQueryMs,
    )
}

private fun parsePostgresDatabaseConfig(
    get: ConfigLookup,
    slowQueryMs: Long,
    errors: MutableMap<String, String>,
): DatabaseConfig.Postgres {
    val url = get("DATABASE_URL", "miru.database.postgres.url", null).orEmpty()
    val readUrl = get("DATABASE_READ_URL", "miru.database.postgres.readUrl", null)
    val user = get("DATABASE_USER", "miru.database.postgres.user", null).orEmpty()
    val password = get("DATABASE_PASSWORD", "miru.database.postgres.password", null).orEmpty()
    val maxPool =
        parsePositiveInt(
            envKey = "DATABASE_MAX_POOL_SIZE",
            hoconPath = "miru.database.postgres.maxPoolSize",
            default = DatabaseConfig.Postgres.DEFAULT_MAX_POOL_SIZE,
            get = get,
            errors = errors,
        )
    val readMaxPool =
        parsePositiveInt(
            envKey = "DATABASE_READ_MAX_POOL_SIZE",
            hoconPath = "miru.database.postgres.readMaxPoolSize",
            default = DatabaseConfig.Postgres.DEFAULT_READ_POOL_SIZE,
            get = get,
            errors = errors,
        )
    val statementTimeoutMs =
        parseBoundedInt(
            envKey = "DATABASE_STATEMENT_TIMEOUT_MS",
            hoconPath = "miru.database.postgres.statementTimeoutMs",
            default = DatabaseConfig.Postgres.DEFAULT_STATEMENT_TIMEOUT_MS,
            min = 0,
            max = DatabaseConfig.Postgres.MAX_STATEMENT_TIMEOUT_MS,
            get = get,
            errors = errors,
        )
    val readStatementTimeoutMs =
        parseBoundedInt(
            envKey = "DATABASE_READ_STATEMENT_TIMEOUT_MS",
            hoconPath = "miru.database.postgres.readStatementTimeoutMs",
            default = DatabaseConfig.Postgres.DEFAULT_READ_STATEMENT_TIMEOUT_MS,
            min = 0,
            max = DatabaseConfig.Postgres.MAX_STATEMENT_TIMEOUT_MS,
            get = get,
            errors = errors,
        )
    val brinIndexEnabled =
        parseBooleanFlag("DATABASE_PG_BRIN_ENABLED", "miru.database.postgres.brinIndexEnabled", false, get, errors)

    validatePostgresJdbcUrl(url, isReadUrl = false)?.let { errors["DATABASE_URL"] = it }
    if (readUrl != null) {
        validatePostgresJdbcUrl(readUrl, isReadUrl = true)?.let { errors["DATABASE_READ_URL"] = it }
    }
    if (user.isBlank()) {
        errors["DATABASE_USER"] = "is required when DB_ENGINE=postgres"
    }
    if (password.isBlank()) {
        errors["DATABASE_PASSWORD"] = "is required when DB_ENGINE=postgres"
    }

    return DatabaseConfig.Postgres(
        url = url,
        user = user,
        password = password,
        maxPoolSize = maxPool,
        readUrl = readUrl,
        readMaxPoolSize = readMaxPool,
        statementTimeoutMs = statementTimeoutMs,
        readStatementTimeoutMs = readStatementTimeoutMs,
        brinIndexEnabled = brinIndexEnabled,
        slowQueryMs = slowQueryMs,
    )
}

private fun parsePositiveInt(
    envKey: String,
    hoconPath: String,
    default: Int,
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): Int {
    val raw = get(envKey, hoconPath, null) ?: return default
    val parsed = raw.toIntOrNull()
    if (parsed == null || parsed < 1) {
        errors[envKey] = "must be an integer >= 1"
        return default
    }
    return parsed
}

private fun parseSecurityConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): SecurityConfig {
    val encryptionKey = get("MIRU_ENCRYPTION_KEY", "miru.security.encryptionKey", null)
    if (encryptionKey != null && encryptionKey.length < CredentialCrypto.MIN_KEY_LENGTH) {
        errors["MIRU_ENCRYPTION_KEY"] = "must be at least ${CredentialCrypto.MIN_KEY_LENGTH} characters when set"
    }
    return SecurityConfig(encryptionKey = encryptionKey)
}

private fun parseTautulliCompatConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): TautulliCompatConfig =
    TautulliCompatConfig(
        enabled = parseBooleanFlag("ENABLE_TAUTULLI_COMPAT_API", "miru.tautulliCompat.enabled", false, get, errors),
    )

private fun parseIntegrationsConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): IntegrationsConfig =
    IntegrationsConfig(
        seerr = parseSeerrIntegrationConfig(get, errors),
    )

private fun parseNotificationsConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): NotificationsConfig =
    NotificationsConfig(
        enabled = parseBooleanFlag("ENABLE_NOTIFICATIONS", "miru.notifications.enabled", true, get, errors),
    )

private fun parseMediaRequestsConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): MediaRequestsConfig =
    MediaRequestsConfig(
        enabled = parseBooleanFlag("ENABLE_MEDIA_REQUESTS", "miru.requests.enabled", true, get, errors),
        allowTriage = parseBooleanFlag("MEDIA_REQUESTS_ALLOW_TRIAGE", "miru.requests.allowTriage", true, get, errors),
    )

private fun parseReportedIssuesConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): ReportedIssuesConfig =
    ReportedIssuesConfig(
        enabled = parseBooleanFlag("ENABLE_REPORTED_ISSUES", "miru.issues.enabled", true, get, errors),
    )

private fun parseUpdateCheckConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): UpdateCheckConfig =
    UpdateCheckConfig(
        enabled = parseBooleanFlag("UPDATE_CHECK_ENABLED", "miru.updateCheck.enabled", true, get, errors),
    )

private fun parseTelemetryConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): TelemetryConfig {
    val enabled = parseBooleanFlag("TELEMETRY_ENABLED", "miru.telemetry.enabled", true, get, errors)
    val dntRaw = get("DO_NOT_TRACK", "miru.telemetry.doNotTrack", null)
    val doNotTrack = dntRaw != null && (dntRaw == "1" || dntRaw.equals("true", ignoreCase = true))
    return TelemetryConfig(enabled = enabled && !doNotTrack)
}

private fun parseWebPushConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): WebPushConfig {
    val enabled = parseBooleanFlag("WEB_PUSH_ENABLED", "miru.webPush.enabled", true, get, errors)
    val subject = get("WEB_PUSH_SUBJECT", "miru.webPush.subject", null) ?: WebPushConfig.DEFAULT_SUBJECT
    val validSubject =
        subject.length <= WebPushConfig.MAX_SUBJECT_LENGTH &&
            (subject.startsWith("mailto:") || subject.startsWith("https://")) &&
            subject.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
    if (!validSubject) {
        errors["WEB_PUSH_SUBJECT"] = "must be a valid mailto: or https:// URI (max ${WebPushConfig.MAX_SUBJECT_LENGTH} chars)"
    }
    return WebPushConfig(enabled = enabled, subject = subject)
}

private fun parseMetricsConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): MetricsConfig {
    val enabled = parseBooleanFlag("METRICS_ENABLED", "miru.metrics.enabled", false, get, errors)
    val host = get("METRICS_HOST", "miru.metrics.host", null) ?: MetricsConfig.DEFAULT_HOST
    val portRaw = get("METRICS_PORT", "miru.metrics.port", null) ?: MetricsConfig.DEFAULT_PORT.toString()
    val port = portRaw.toIntOrNull()
    if (port == null || port !in 1..MAX_PORT) {
        errors["METRICS_PORT"] = "must be an integer between 1 and $MAX_PORT"
    }

    return MetricsConfig(
        enabled = enabled,
        host = host,
        port = port ?: MetricsConfig.DEFAULT_PORT,
    )
}

private fun parseStatsCacheConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): StatsCacheConfig {
    val maxMegabytes =
        parseBoundedInt(
            envKey = "STATS_CACHE_MAX_MB",
            hoconPath = "miru.statsCache.maxMb",
            default = StatsCacheConfig.DEFAULT_MAX_MEGABYTES,
            min = 0,
            max = StatsCacheConfig.MAX_MEGABYTES,
            get = get,
            errors = errors,
        )
    val ttlSeconds =
        parseBoundedInt(
            envKey = "STATS_CACHE_TTL_SECONDS",
            hoconPath = "miru.statsCache.ttlSeconds",
            default = StatsCacheConfig.DEFAULT_TTL_SECONDS,
            min = 1,
            max = StatsCacheConfig.MAX_TTL_SECONDS,
            get = get,
            errors = errors,
        )
    val staleWhileRevalidateSeconds =
        parseBoundedInt(
            envKey = "STATS_CACHE_SWR_SECONDS",
            hoconPath = "miru.statsCache.staleWhileRevalidateSeconds",
            default = StatsCacheConfig.DEFAULT_STALE_WHILE_REVALIDATE_SECONDS,
            min = 0,
            max = StatsCacheConfig.MAX_STALE_WHILE_REVALIDATE_SECONDS,
            get = get,
            errors = errors,
        )

    return StatsCacheConfig(
        maxMegabytes = maxMegabytes,
        ttlSeconds = ttlSeconds,
        staleWhileRevalidateSeconds = staleWhileRevalidateSeconds,
    )
}

private fun parseAnalyticsConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): AnalyticsConfig {
    val maxConcurrentReads =
        parseBoundedInt(
            envKey = "ANALYTICS_MAX_CONCURRENT_READS",
            hoconPath = "miru.analytics.maxConcurrentReads",
            default = AnalyticsConfig.DEFAULT_MAX_CONCURRENT_READS,
            min = AnalyticsConfig.MIN_MAX_CONCURRENT_READS,
            max = AnalyticsConfig.MAX_MAX_CONCURRENT_READS,
            get = get,
            errors = errors,
        )
    val readAcquireTimeoutMs =
        parseBoundedInt(
            envKey = "ANALYTICS_READ_ACQUIRE_TIMEOUT_MS",
            hoconPath = "miru.analytics.readAcquireTimeoutMs",
            default = AnalyticsConfig.DEFAULT_READ_ACQUIRE_TIMEOUT_MS.toInt(),
            min = AnalyticsConfig.MIN_READ_ACQUIRE_TIMEOUT_MS,
            max = AnalyticsConfig.MAX_READ_ACQUIRE_TIMEOUT_MS,
            get = get,
            errors = errors,
        ).toLong()
    return AnalyticsConfig(
        maxConcurrentReads = maxConcurrentReads,
        readAcquireTimeoutMs = readAcquireTimeoutMs,
    )
}

private fun parseArtworkCacheConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): ArtworkCacheConfig {
    val maxMegabytes =
        parseBoundedInt(
            envKey = "ARTWORK_CACHE_MAX_MB",
            hoconPath = "miru.artworkCache.maxMb",
            default = ArtworkCacheConfig.DEFAULT_MAX_MEGABYTES,
            min = 0,
            max = ArtworkCacheConfig.MAX_MEGABYTES,
            get = get,
            errors = errors,
        )
    val ttlSeconds =
        parseBoundedInt(
            envKey = "ARTWORK_CACHE_TTL_SECONDS",
            hoconPath = "miru.artworkCache.ttlSeconds",
            default = ArtworkCacheConfig.DEFAULT_TTL_SECONDS,
            min = ArtworkCacheConfig.MIN_TTL_SECONDS,
            max = ArtworkCacheConfig.MAX_TTL_SECONDS,
            get = get,
            errors = errors,
        )
    val negativeTtlSeconds =
        parseBoundedInt(
            envKey = "ARTWORK_CACHE_NEGATIVE_TTL_SECONDS",
            hoconPath = "miru.artworkCache.negativeTtlSeconds",
            default = ArtworkCacheConfig.DEFAULT_NEGATIVE_TTL_SECONDS,
            min = 0,
            max = ArtworkCacheConfig.MAX_NEGATIVE_TTL_SECONDS,
            get = get,
            errors = errors,
        )
    val diskMaxMegabytes =
        parseBoundedInt(
            envKey = "ARTWORK_CACHE_DISK_MAX_MB",
            hoconPath = "miru.artworkCache.diskMaxMb",
            default = ArtworkCacheConfig.DEFAULT_DISK_MAX_MEGABYTES,
            min = 0,
            max = ArtworkCacheConfig.MAX_DISK_MAX_MEGABYTES,
            get = get,
            errors = errors,
        )
    val diskTtlSeconds =
        parseBoundedInt(
            envKey = "ARTWORK_CACHE_DISK_TTL_SECONDS",
            hoconPath = "miru.artworkCache.diskTtlSeconds",
            default = ArtworkCacheConfig.DEFAULT_DISK_TTL_SECONDS,
            min = ArtworkCacheConfig.MIN_DISK_TTL_SECONDS,
            max = ArtworkCacheConfig.MAX_DISK_TTL_SECONDS,
            get = get,
            errors = errors,
        )
    val diskDir = get("ARTWORK_CACHE_DISK_DIR", "miru.artworkCache.diskDir", null)
    val rawImageLibPath = get("MIRU_IMAGE_LIB_PATH", "miru.artworkCache.imageLibPath", null)
    val imageLibPath =
        if (rawImageLibPath != null && containsControlChars(rawImageLibPath)) {
            errors["MIRU_IMAGE_LIB_PATH"] = "must not contain control characters"
            null
        } else {
            rawImageLibPath?.trim()?.takeIf { it.isNotEmpty() }
        }
    return ArtworkCacheConfig(
        maxMegabytes = maxMegabytes,
        ttlSeconds = ttlSeconds,
        negativeTtlSeconds = negativeTtlSeconds,
        diskMaxMegabytes = diskMaxMegabytes,
        diskTtlSeconds = diskTtlSeconds,
        diskDir = diskDir,
        imageLibPath = imageLibPath,
    )
}

private fun parseTautulliImportConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): TautulliImportConfig {
    val maxRaw =
        get("TAUTULLI_MAX_IMPORT_BYTES", "miru.tautulliImport.maxUploadBytes", null)
            ?: TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES.toString()
    val maxUploadBytes = maxRaw.toLongOrNull()
    if (
        maxUploadBytes == null ||
        maxUploadBytes !in TautulliImportConfig.MIN_MAX_UPLOAD_BYTES..TautulliImportConfig.MAX_MAX_UPLOAD_BYTES
    ) {
        errors["TAUTULLI_MAX_IMPORT_BYTES"] =
            "must be an integer between ${TautulliImportConfig.MIN_MAX_UPLOAD_BYTES} " +
            "and ${TautulliImportConfig.MAX_MAX_UPLOAD_BYTES}"
    }
    val tmpDir = get("TAUTULLI_IMPORT_TMP_DIR", "miru.tautulliImport.tmpDir", null)
    return TautulliImportConfig(
        maxUploadBytes = maxUploadBytes ?: TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES,
        tmpDir = tmpDir,
    )
}

private fun parseLeaderElectionConfig(
    get: ConfigLookup,
    database: DatabaseConfig,
    errors: MutableMap<String, String>,
): LeaderElectionConfig {
    val enabled = parseBooleanFlag("LEADER_ELECTION_ENABLED", "miru.leaderElection.enabled", false, get, errors)
    if (enabled && database !is DatabaseConfig.Postgres) {
        errors["LEADER_ELECTION_ENABLED"] =
            "requires DB_ENGINE=postgres (SQLite deployments must use Recreate or StatefulSet)"
    }

    val lockKeyRaw = get("LEADER_ELECTION_LOCK_KEY", "miru.leaderElection.lockKey", null)
    val lockKey =
        if (lockKeyRaw == null) {
            LeaderElectionConfig.DEFAULT_LOCK_KEY
        } else {
            lockKeyRaw.toLongOrNull().also { parsed ->
                if (parsed == null) {
                    errors["LEADER_ELECTION_LOCK_KEY"] = "must be a valid 64-bit integer"
                }
            } ?: LeaderElectionConfig.DEFAULT_LOCK_KEY
        }

    val retryIntervalSeconds =
        parseBoundedInt(
            envKey = "LEADER_ELECTION_RETRY_INTERVAL_SECONDS",
            hoconPath = "miru.leaderElection.retryIntervalSeconds",
            default = LeaderElectionConfig.DEFAULT_RETRY_INTERVAL_SECONDS,
            min = LeaderElectionConfig.MIN_RETRY_INTERVAL_SECONDS,
            max = LeaderElectionConfig.MAX_RETRY_INTERVAL_SECONDS,
            get = get,
            errors = errors,
        )
    val healthCheckIntervalSeconds =
        parseBoundedInt(
            envKey = "LEADER_ELECTION_HEALTH_CHECK_INTERVAL_SECONDS",
            hoconPath = "miru.leaderElection.healthCheckIntervalSeconds",
            default = LeaderElectionConfig.DEFAULT_HEALTH_CHECK_INTERVAL_SECONDS,
            min = LeaderElectionConfig.MIN_HEALTH_CHECK_INTERVAL_SECONDS,
            max = LeaderElectionConfig.MAX_HEALTH_CHECK_INTERVAL_SECONDS,
            get = get,
            errors = errors,
        )

    return LeaderElectionConfig(
        enabled = enabled,
        lockKey = lockKey,
        retryIntervalSeconds = retryIntervalSeconds,
        healthCheckIntervalSeconds = healthCheckIntervalSeconds,
    )
}

private fun parseSessionConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): SessionConfig {
    val minPlayRaw =
        get("MIN_PLAY_DURATION_SECONDS", "miru.session.minPlayDurationSeconds", null)
            ?: SessionConfig.DEFAULT_MIN_PLAY_DURATION_SECONDS.toString()
    val minPlay = minPlayRaw.toIntOrNull()
    if (minPlay == null || minPlay < 0) {
        errors["MIN_PLAY_DURATION_SECONDS"] = "must be an integer >= 0"
    }

    val mergeRaw =
        get("RESUME_MERGE_WINDOW_SECONDS", "miru.session.resumeMergeWindowSeconds", null)
            ?: SessionConfig.DEFAULT_RESUME_MERGE_WINDOW_SECONDS.toString()
    val mergeWindow = mergeRaw.toIntOrNull()
    if (mergeWindow == null || mergeWindow < 0) {
        errors["RESUME_MERGE_WINDOW_SECONDS"] = "must be an integer >= 0"
    }

    val continuationMergeRaw =
        get("CONTINUATION_MERGE_WINDOW_SECONDS", "miru.session.continuationMergeWindowSeconds", null)
            ?: SessionConfig.DEFAULT_CONTINUATION_MERGE_WINDOW_SECONDS.toString()
    val continuationMergeWindow = continuationMergeRaw.toIntOrNull()
    if (continuationMergeWindow == null || continuationMergeWindow < 0) {
        errors["CONTINUATION_MERGE_WINDOW_SECONDS"] = "must be an integer >= 0"
    }

    val threshold =
        parseBoundedInt(
            envKey = "WATCHED_THRESHOLD_PERCENT",
            hoconPath = "miru.session.watchedThresholdPercent",
            default = SessionConfig.DEFAULT_WATCHED_THRESHOLD_PERCENT,
            min = 1,
            max = MAX_PERCENT,
            get = get,
            errors = errors,
        )

    return SessionConfig(
        minPlayDurationSeconds = minPlay ?: SessionConfig.DEFAULT_MIN_PLAY_DURATION_SECONDS,
        resumeMergeWindowSeconds = mergeWindow ?: SessionConfig.DEFAULT_RESUME_MERGE_WINDOW_SECONDS,
        continuationMergeWindowSeconds =
            continuationMergeWindow ?: SessionConfig.DEFAULT_CONTINUATION_MERGE_WINDOW_SECONDS,
        watchedThresholdPercent = threshold,
    )
}

private fun parseAuthConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): AuthConfig {
    val modeRaw = (get("AUTH_MODE", "miru.auth.mode", null) ?: "local").lowercase()
    val mode =
        when (modeRaw) {
            "local" -> AuthMode.LOCAL
            "oidc" -> AuthMode.OIDC
            "none" -> AuthMode.NONE
            else -> {
                errors["AUTH_MODE"] = "must be 'local', 'oidc', or 'none', got '$modeRaw'"
                AuthMode.LOCAL
            }
        }

    val allowLocalLogin = parseBooleanFlag("AUTH_ALLOW_LOCAL_LOGIN", "miru.auth.allowLocalLogin", true, get, errors)

    val sessionSecret = get("AUTH_SESSION_SECRET", "miru.auth.sessionSecret", null).orEmpty()
    if (mode != AuthMode.NONE && sessionSecret.length < MIN_SESSION_SECRET_LENGTH) {
        errors["AUTH_SESSION_SECRET"] = "must be at least $MIN_SESSION_SECRET_LENGTH characters when AUTH_MODE != none"
    }

    val adminUsername = get("MIRU_ADMIN_USERNAME", "miru.auth.adminUsername", null)
    val adminPassword = get("MIRU_ADMIN_PASSWORD", "miru.auth.adminPassword", null)
    validateBootstrapAdminCredentials(adminUsername, adminPassword, errors)

    val oidc = parseOidcConfig(mode = mode, get = get, errors = errors)
    val cookieSecure = parseCookieSecureMode(get = get, errors = errors)
    val rateLimit = parseAuthRateLimitConfig(get = get, errors = errors)
    val localLoginEnabled = mode == AuthMode.LOCAL && allowLocalLogin
    val oidcEnabled = mode != AuthMode.NONE && oidc.enabled

    if (mode != AuthMode.NONE && !localLoginEnabled && !oidcEnabled) {
        errors["AUTH_ALLOW_LOCAL_LOGIN"] =
            "at least one authentication provider (local or OIDC) must be enabled when AUTH_MODE != none"
    }

    return AuthConfig(
        mode = mode,
        sessionSecret = sessionSecret,
        adminUsername = adminUsername,
        adminPassword = adminPassword,
        allowLocalLogin = allowLocalLogin,
        cookieSecure = cookieSecure,
        rateLimit = rateLimit,
        oidc = oidc,
    )
}

private fun validateBootstrapAdminCredentials(
    adminUsername: String?,
    adminPassword: String?,
    errors: MutableMap<String, String>,
) {
    if (adminUsername != null && adminPassword == null) {
        errors["MIRU_ADMIN_PASSWORD"] = "is required when MIRU_ADMIN_USERNAME is set"
    } else if (adminPassword != null && adminUsername == null) {
        errors["MIRU_ADMIN_USERNAME"] = "is required when MIRU_ADMIN_PASSWORD is set"
    } else if (adminPassword != null) {
        PasswordPolicy.validationError(adminPassword)?.let { message ->
            errors["MIRU_ADMIN_PASSWORD"] = message
        }
    }
}

private fun parseCookieSecureMode(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): CookieSecureMode {
    val raw = get("AUTH_COOKIE_SECURE", "miru.auth.cookieSecure", null) ?: return CookieSecureMode.AUTO
    return when (raw.lowercase()) {
        "auto" -> CookieSecureMode.AUTO
        "true", "always" -> CookieSecureMode.ALWAYS
        "false", "never" -> CookieSecureMode.NEVER
        else -> {
            errors["AUTH_COOKIE_SECURE"] = "must be 'auto', 'true', or 'false', got '$raw'"
            CookieSecureMode.AUTO
        }
    }
}

private fun parseAuthRateLimitConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): AuthRateLimitConfig {
    val enabled = parseBooleanFlag("AUTH_RATE_LIMIT_ENABLED", "miru.auth.rateLimit.enabled", true, get, errors)
    val windowSeconds =
        parseBoundedInt(
            envKey = "AUTH_RATE_LIMIT_WINDOW_SECONDS",
            hoconPath = "miru.auth.rateLimit.windowSeconds",
            default = AuthRateLimitConfig.DEFAULT_WINDOW_SECONDS,
            min = AuthRateLimitConfig.MIN_WINDOW_SECONDS,
            max = AuthRateLimitConfig.MAX_WINDOW_SECONDS,
            get = get,
            errors = errors,
        )
    val loginMaxPerIp =
        parseBoundedInt(
            envKey = "AUTH_RATE_LIMIT_LOGIN_MAX_ATTEMPTS",
            hoconPath = "miru.auth.rateLimit.loginMaxAttempts",
            default = AuthRateLimitConfig.DEFAULT_LOGIN_MAX_PER_IP,
            min = AuthRateLimitConfig.MIN_ATTEMPTS,
            max = AuthRateLimitConfig.MAX_ATTEMPTS,
            get = get,
            errors = errors,
        )
    val loginMaxFailuresPerAccount =
        parseBoundedInt(
            envKey = "AUTH_RATE_LIMIT_ACCOUNT_MAX_FAILURES",
            hoconPath = "miru.auth.rateLimit.accountMaxFailures",
            default = AuthRateLimitConfig.DEFAULT_LOGIN_MAX_FAILURES_PER_ACCOUNT,
            min = AuthRateLimitConfig.MIN_ATTEMPTS,
            max = AuthRateLimitConfig.MAX_ATTEMPTS,
            get = get,
            errors = errors,
        )
    val setupMaxPerIp =
        parseBoundedInt(
            envKey = "AUTH_RATE_LIMIT_SETUP_MAX_ATTEMPTS",
            hoconPath = "miru.auth.rateLimit.setupMaxAttempts",
            default = AuthRateLimitConfig.DEFAULT_SETUP_MAX_PER_IP,
            min = AuthRateLimitConfig.MIN_ATTEMPTS,
            max = AuthRateLimitConfig.MAX_ATTEMPTS,
            get = get,
            errors = errors,
        )

    return AuthRateLimitConfig(
        enabled = enabled,
        windowSeconds = windowSeconds,
        loginMaxPerIp = loginMaxPerIp,
        loginMaxFailuresPerAccount = loginMaxFailuresPerAccount,
        setupMaxPerIp = setupMaxPerIp,
    )
}

private fun parseOidcConfig(
    mode: AuthMode,
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): OidcConfig {
    val enabledRaw = get("OIDC_ENABLED", "miru.auth.oidc.enabled", null)
    val parsedEnabled =
        if (enabledRaw != null) {
            enabledRaw.toBooleanStrictOrNull().also { parsed ->
                if (parsed == null) {
                    errors["OIDC_ENABLED"] = "must be 'true' or 'false'"
                }
            }
        } else {
            mode == AuthMode.OIDC
        }

    if (mode == AuthMode.OIDC && parsedEnabled == false) {
        errors["OIDC_ENABLED"] = "must be 'true' when AUTH_MODE=oidc"
    }

    val enabled = parsedEnabled ?: (mode == AuthMode.OIDC)
    val issuerUrl = get("OIDC_ISSUER_URL", "miru.auth.oidc.issuerUrl", null).orEmpty().trimEnd('/')
    val clientId = get("OIDC_CLIENT_ID", "miru.auth.oidc.clientId", null).orEmpty()
    val clientSecret = get("OIDC_CLIENT_SECRET", "miru.auth.oidc.clientSecret", null).orEmpty()
    val redirectUri = get("OIDC_REDIRECT_URI", "miru.auth.oidc.redirectUri", null).orEmpty()
    val displayName = get("OIDC_DISPLAY_NAME", "miru.auth.oidc.displayName", null) ?: "SSO"
    val scopesRaw = get("OIDC_SCOPES", "miru.auth.oidc.scopes", null) ?: "openid,profile,email,groups"
    val scopes =
        scopesRaw
            .split(',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    val groupsClaim = get("OIDC_GROUPS_CLAIM", "miru.auth.oidc.groupsClaim", null) ?: "groups"
    val adminGroups = parseCsvSet(get("OIDC_ADMIN_GROUPS", "miru.auth.oidc.adminGroups", null))
    val userGroups = parseCsvSet(get("OIDC_USER_GROUPS", "miru.auth.oidc.userGroups", null))
    val autoLinkByEmail = parseBooleanFlag("OIDC_AUTO_LINK_BY_EMAIL", "miru.auth.oidc.autoLinkByEmail", true, get, errors)

    val postLogoutRedirectUri = get("OIDC_POST_LOGOUT_REDIRECT_URI", "miru.auth.oidc.postLogoutRedirectUri", null)
    if (postLogoutRedirectUri != null && !isValidHttpUrl(postLogoutRedirectUri)) {
        errors["OIDC_POST_LOGOUT_REDIRECT_URI"] = "must be a valid http:// or https:// URL"
    }

    if (mode != AuthMode.NONE && enabled) {
        validateRequiredOidcFields(issuerUrl, clientId, redirectUri, adminGroups, userGroups, errors)
    }

    return OidcConfig(
        enabled = enabled,
        issuerUrl = issuerUrl,
        clientId = clientId,
        clientSecret = clientSecret,
        redirectUri = redirectUri,
        displayName = displayName,
        scopes = scopes.ifEmpty { OidcConfig.DEFAULT_SCOPES },
        groupsClaim = groupsClaim,
        adminGroups = adminGroups,
        userGroups = userGroups,
        autoLinkByEmail = autoLinkByEmail,
        postLogoutRedirectUri = postLogoutRedirectUri,
    )
}

private fun validateRequiredOidcFields(
    issuerUrl: String,
    clientId: String,
    redirectUri: String,
    adminGroups: Set<String>,
    userGroups: Set<String>,
    errors: MutableMap<String, String>,
) {
    if (issuerUrl.isBlank() || !isValidHttpUrl(issuerUrl)) {
        errors["OIDC_ISSUER_URL"] = "must be a valid http:// or https:// URL when OIDC is enabled"
    }
    if (clientId.isBlank()) {
        errors["OIDC_CLIENT_ID"] = "is required when OIDC is enabled"
    }
    if (redirectUri.isBlank() || !isValidHttpUrl(redirectUri)) {
        errors["OIDC_REDIRECT_URI"] = "must be a valid http:// or https:// URL when OIDC is enabled"
    }
    if (adminGroups.isEmpty() && userGroups.isEmpty()) {
        errors["OIDC_ADMIN_GROUPS"] = "at least one group must be configured across OIDC_ADMIN_GROUPS or OIDC_USER_GROUPS"
    }
}

private fun parseBackupConfig(
    get: ConfigLookup,
    security: SecurityConfig,
    errors: MutableMap<String, String>,
): BackupConfig {
    val rawDir = get("BACKUP_DIR", "miru.backup.dir", null)
    val dir =
        if (rawDir != null && containsControlChars(rawDir)) {
            errors["BACKUP_DIR"] = "must not contain control characters"
            null
        } else {
            rawDir?.trim()?.takeIf { it.isNotEmpty() }
        }

    val autoEnabled = parseBooleanFlag("BACKUP_AUTO_ENABLED", "miru.backup.autoEnabled", true, get, errors)
    val scheduleCronRaw =
        get("BACKUP_SCHEDULE_CRON", "miru.backup.scheduleCron", null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: BackupConfig.DEFAULT_SCHEDULE_CRON
    val scheduleCron =
        if (CronExpression.parse(scheduleCronRaw).isLeft()) {
            errors["BACKUP_SCHEDULE_CRON"] = "must be a valid 5-field UTC cron expression"
            BackupConfig.DEFAULT_SCHEDULE_CRON
        } else {
            scheduleCronRaw
        }

    val retentionCount =
        parseBoundedInt(
            envKey = "BACKUP_RETENTION_COUNT",
            hoconPath = "miru.backup.retentionCount",
            default = BackupConfig.DEFAULT_RETENTION_COUNT,
            min = BackupConfig.MIN_RETENTION_COUNT,
            max = BackupConfig.MAX_RETENTION_COUNT,
            get = get,
            errors = errors,
        )
    val retentionDays =
        parseBoundedInt(
            envKey = "BACKUP_RETENTION_DAYS",
            hoconPath = "miru.backup.retentionDays",
            default = BackupConfig.DEFAULT_RETENTION_DAYS,
            min = BackupConfig.MIN_RETENTION_DAYS,
            max = BackupConfig.MAX_RETENTION_DAYS,
            get = get,
            errors = errors,
        )

    if (autoEnabled && retentionCount == 0 && retentionDays == 0) {
        errors["BACKUP_RETENTION_COUNT"] =
            "at least one of BACKUP_RETENTION_COUNT or BACKUP_RETENTION_DAYS must be >= 1 when BACKUP_AUTO_ENABLED=true"
    }

    val s3 = parseBackupS3Config(get, security, errors)
    return BackupConfig(
        dir = dir,
        autoEnabled = autoEnabled,
        scheduleCron = scheduleCron,
        retentionCount = retentionCount,
        retentionDays = retentionDays,
        s3 = s3,
    )
}

private fun parseBackupS3Config(
    get: ConfigLookup,
    security: SecurityConfig,
    errors: MutableMap<String, String>,
): BackupS3Config {
    val enabled = parseBooleanFlag("BACKUP_S3_ENABLED", "miru.backup.s3.enabled", false, get, errors)
    val endpoint =
        get("BACKUP_S3_ENDPOINT", "miru.backup.s3.endpoint", null)?.let { raw ->
            S3EndpointUrlSafety.validateEndpoint(raw).fold(
                ifLeft = { err ->
                    errors["BACKUP_S3_ENDPOINT"] = err.fieldErrors["endpoint"] ?: err.message
                    null
                },
                ifRight = { it },
            )
        }
    val rawRegion = get("BACKUP_S3_REGION", "miru.backup.s3.region", null) ?: BackupS3Config.DEFAULT_REGION
    val region =
        S3EndpointUrlSafety.validateRegion(rawRegion).fold(
            ifLeft = { err ->
                errors["BACKUP_S3_REGION"] = err.fieldErrors["region"] ?: err.message
                BackupS3Config.DEFAULT_REGION
            },
            ifRight = { it },
        )
    val bucket =
        get("BACKUP_S3_BUCKET", "miru.backup.s3.bucket", null)?.let { raw ->
            S3EndpointUrlSafety.validateBucket(raw).fold(
                ifLeft = { err ->
                    errors["BACKUP_S3_BUCKET"] = err.fieldErrors["bucket"] ?: err.message
                    null
                },
                ifRight = { it },
            )
        }
    val rawPrefix = get("BACKUP_S3_PREFIX", "miru.backup.s3.prefix", null) ?: BackupS3Config.DEFAULT_PREFIX
    val prefix =
        S3EndpointUrlSafety.normalizePrefix(rawPrefix).fold(
            ifLeft = { err ->
                errors["BACKUP_S3_PREFIX"] = err.fieldErrors["prefix"] ?: err.message
                BackupS3Config.DEFAULT_PREFIX
            },
            ifRight = { it },
        )
    val accessKeyId = get("BACKUP_S3_ACCESS_KEY_ID", "miru.backup.s3.accessKeyId", null)
    val secretAccessKey = get("BACKUP_S3_SECRET_ACCESS_KEY", "miru.backup.s3.secretAccessKey", null)
    val forcePathStyle = parseBooleanFlag("BACKUP_S3_FORCE_PATH_STYLE", "miru.backup.s3.forcePathStyle", false, get, errors)
    val storageMode = parseBackupS3StorageMode(get, errors)
    val clientEncryption =
        parseBooleanFlag("BACKUP_S3_CLIENT_ENCRYPTION", "miru.backup.s3.clientEncryption", false, get, errors)
    val encryptionKey = get("BACKUP_S3_ENCRYPTION_KEY", "miru.backup.s3.encryptionKey", null)
    if (encryptionKey != null && encryptionKey.length < CredentialCrypto.MIN_KEY_LENGTH) {
        errors["BACKUP_S3_ENCRYPTION_KEY"] = "must be at least ${CredentialCrypto.MIN_KEY_LENGTH} characters when set"
    }
    val retentionCount =
        parseOptionalBoundedInt(
            envKey = "BACKUP_S3_RETENTION_COUNT",
            hoconPath = "miru.backup.s3.retentionCount",
            min = BackupConfig.MIN_RETENTION_COUNT,
            max = BackupConfig.MAX_RETENTION_COUNT,
            get = get,
            errors = errors,
        )
    val retentionDays =
        parseOptionalBoundedInt(
            envKey = "BACKUP_S3_RETENTION_DAYS",
            hoconPath = "miru.backup.s3.retentionDays",
            min = BackupConfig.MIN_RETENTION_DAYS,
            max = BackupConfig.MAX_RETENTION_DAYS,
            get = get,
            errors = errors,
        )

    if (enabled) {
        validateRequiredBackupS3Fields(endpoint, bucket, accessKeyId, secretAccessKey, clientEncryption, encryptionKey, security, errors)
    }

    return BackupS3Config(
        enabled = enabled,
        endpoint = endpoint,
        region = region,
        bucket = bucket,
        prefix = prefix,
        accessKeyId = accessKeyId,
        secretAccessKey = secretAccessKey,
        forcePathStyle = forcePathStyle,
        storageMode = storageMode,
        clientEncryption = clientEncryption,
        encryptionKey = encryptionKey,
        retentionCount = retentionCount,
        retentionDays = retentionDays,
    )
}

private fun parseBackupS3StorageMode(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): BackupS3StorageMode {
    val raw = get("BACKUP_S3_STORAGE_MODE", "miru.backup.s3.storageMode", null) ?: return BackupS3StorageMode.MIRROR
    return BackupS3StorageMode.fromWireOrNull(raw).also { parsed ->
        if (parsed == null) {
            errors["BACKUP_S3_STORAGE_MODE"] = "must be 'mirror' or 'upload_only', got '$raw'"
        }
    } ?: BackupS3StorageMode.MIRROR
}

private fun validateRequiredBackupS3Fields(
    endpoint: String?,
    bucket: String?,
    accessKeyId: String?,
    secretAccessKey: String?,
    clientEncryption: Boolean,
    encryptionKey: String?,
    security: SecurityConfig,
    errors: MutableMap<String, String>,
) {
    if (endpoint == null && "BACKUP_S3_ENDPOINT" !in errors) {
        errors["BACKUP_S3_ENDPOINT"] = "is required when BACKUP_S3_ENABLED=true"
    }
    if (bucket == null && "BACKUP_S3_BUCKET" !in errors) {
        errors["BACKUP_S3_BUCKET"] = "is required when BACKUP_S3_ENABLED=true"
    }
    if (accessKeyId.isNullOrBlank()) {
        errors["BACKUP_S3_ACCESS_KEY_ID"] = "is required when BACKUP_S3_ENABLED=true"
    }
    if (secretAccessKey.isNullOrBlank()) {
        errors["BACKUP_S3_SECRET_ACCESS_KEY"] = "is required when BACKUP_S3_ENABLED=true"
    }
    val effectiveEncryptionKey = encryptionKey ?: security.encryptionKey
    if (clientEncryption && effectiveEncryptionKey.isNullOrBlank()) {
        errors["BACKUP_S3_CLIENT_ENCRYPTION"] =
            "requires BACKUP_S3_ENCRYPTION_KEY or MIRU_ENCRYPTION_KEY (at least ${CredentialCrypto.MIN_KEY_LENGTH} characters)"
    }
}

private fun parseGuardrailsConfig(
    get: ConfigLookup,
    errors: MutableMap<String, String>,
): GuardrailsConfig {
    val transcode4kMode =
        parseGuardrailMode(
            envKey = "GUARDRAIL_4K_TRANSCODE_MODE",
            raw = get("GUARDRAIL_4K_TRANSCODE_MODE", "miru.guardrails.transcode4k.mode", null),
            errors = errors,
        )
    val transcode4kMessage =
        parseGuardrailMessage(
            envKey = "GUARDRAIL_4K_TRANSCODE_MESSAGE",
            raw = get("GUARDRAIL_4K_TRANSCODE_MESSAGE", "miru.guardrails.transcode4k.message", null),
            default = GuardrailsConfig.DEFAULT_TRANSCODE_4K_MESSAGE,
            errors = errors,
        )

    val pausedTimeoutMode =
        parseGuardrailMode(
            envKey = "GUARDRAIL_PAUSED_TIMEOUT_MODE",
            raw = get("GUARDRAIL_PAUSED_TIMEOUT_MODE", "miru.guardrails.pausedTimeout.mode", null),
            errors = errors,
        )
    val pausedMinutes =
        parseBoundedInt(
            envKey = "GUARDRAIL_PAUSED_TIMEOUT_MINUTES",
            hoconPath = "miru.guardrails.pausedTimeout.minutes",
            default = GuardrailsConfig.DEFAULT_PAUSED_TIMEOUT_MINUTES,
            min = GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES,
            max = GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES,
            get = get,
            errors = errors,
        )
    val pausedTimeoutMessage =
        parseGuardrailMessage(
            envKey = "GUARDRAIL_PAUSED_TIMEOUT_MESSAGE",
            raw = get("GUARDRAIL_PAUSED_TIMEOUT_MESSAGE", "miru.guardrails.pausedTimeout.message", null),
            default = GuardrailsConfig.DEFAULT_PAUSED_TIMEOUT_MESSAGE,
            errors = errors,
        )

    val concurrentMode =
        parseGuardrailMode(
            envKey = "GUARDRAIL_CONCURRENT_STREAMS_MODE",
            raw = get("GUARDRAIL_CONCURRENT_STREAMS_MODE", "miru.guardrails.concurrentStreams.mode", null),
            errors = errors,
        )
    val concurrentMax =
        parseBoundedInt(
            envKey = "GUARDRAIL_CONCURRENT_STREAMS_MAX",
            hoconPath = "miru.guardrails.concurrentStreams.max",
            default = GuardrailsConfig.DEFAULT_CONCURRENT_STREAMS_MAX,
            min = GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX,
            max = GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX,
            get = get,
            errors = errors,
        )
    val concurrentMessage =
        parseGuardrailMessage(
            envKey = "GUARDRAIL_CONCURRENT_STREAMS_MESSAGE",
            raw = get("GUARDRAIL_CONCURRENT_STREAMS_MESSAGE", "miru.guardrails.concurrentStreams.message", null),
            default = GuardrailsConfig.DEFAULT_CONCURRENT_STREAMS_MESSAGE,
            errors = errors,
        )

    return GuardrailsConfig(
        transcode4kMode = transcode4kMode,
        transcode4kMessage = transcode4kMessage,
        pausedTimeoutMode = pausedTimeoutMode,
        pausedTimeoutMinutes = pausedMinutes,
        pausedTimeoutMessage = pausedTimeoutMessage,
        concurrentStreamsMode = concurrentMode,
        concurrentStreamsMax = concurrentMax,
        concurrentStreamsMessage = concurrentMessage,
    )
}

private fun parseGuardrailMode(
    envKey: String,
    raw: String?,
    errors: MutableMap<String, String>,
): GuardrailMode =
    when (raw?.lowercase()) {
        null, "disabled" -> GuardrailMode.DISABLED
        "warn" -> GuardrailMode.WARN
        "enforce" -> GuardrailMode.ENFORCE
        else -> {
            errors[envKey] = "must be 'disabled', 'warn', or 'enforce', got '$raw'"
            GuardrailMode.DISABLED
        }
    }

private fun parseGuardrailMessage(
    envKey: String,
    raw: String?,
    default: String,
    errors: MutableMap<String, String>,
): String {
    if (raw == null) return default
    if (raw.length > GuardrailsConfig.MAX_MESSAGE_LENGTH || containsControlChars(raw)) {
        errors[envKey] = "must be at most ${GuardrailsConfig.MAX_MESSAGE_LENGTH} characters without control characters"
        return default
    }
    return raw
}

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
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

enum class AuthMode {
    LOCAL,
    OIDC,
    NONE,
}

enum class CookieSecureMode {
    AUTO,
    ALWAYS,
    NEVER,
}

data class ServerConfig(
    val host: String,
    val port: Int,
    val corsAllowedOrigins: List<String> = emptyList(),
    val staticWebDir: String? = null,
    val trustProxyHeaders: Boolean = false,
)

/**
 * Validated, normalized HTTP(S) origin (`scheme://host[:port]`) for CORS and CSRF origin matching.
 */
data class CorsOrigin(
    val scheme: String,
    val host: String,
    val port: Int?,
) {
    val defaultPort: Int
        get() = if (scheme == "https") DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT

    val effectivePort: Int
        get() = port ?: defaultPort

    /** Canonical host[:port] omitting default ports (80/443), matching RFC 6454 / Ktor `allowHost`. */
    val canonicalHostPort: String
        get() = if (port == null || port == defaultPort) host else "$host:$port"

    /** Normalized origin string (`scheme://host` or `scheme://host:port` for non-default ports). */
    val normalized: String
        get() = "$scheme://$canonicalHostPort"

    fun matches(other: CorsOrigin): Boolean =
        scheme == other.scheme && host == other.host && effectivePort == other.effectivePort

    companion object {
        private const val DEFAULT_HTTP_PORT = 80
        private const val DEFAULT_HTTPS_PORT = 443
        private const val MAX_PORT = 65_535
        private val HOST_LABEL_CHAR_REGEX = Regex("^[a-z0-9.-]+$")

        /**
         * Strictly parses an origin string requiring an explicit `http://` or `https://` scheme
         * (case-insensitive) and a valid host (with optional numeric port `1..65535`).
         * Rejects wildcards (`*`), userinfo (`@`), paths/trailing slashes, queries, fragments,
         * whitespace, control characters, and backslashes.
         */
        @Suppress("ReturnCount")
        fun parse(raw: String): CorsOrigin? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || containsDisallowedOriginChar(trimmed)) return null

            val uri = Either.catch { URI(trimmed) }.getOrNull() ?: return null
            if (uri.isOpaque) return null

            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (hasDisallowedUriComponents(uri)) return null

            val rawAuthority = uri.rawAuthority ?: return null
            if ('@' in rawAuthority) return null

            val host = uri.host?.lowercase() ?: return null
            if (!isValidOriginHost(host)) return null

            val port = parseAuthorityPort(rawAuthority, host, uri.port) ?: return null
            return CorsOrigin(scheme = scheme, host = host, port = port.takeIf { it > 0 })
        }

        private fun hasDisallowedUriComponents(uri: URI): Boolean =
            uri.rawUserInfo != null ||
                !uri.rawPath.isNullOrEmpty() ||
                uri.rawQuery != null ||
                uri.rawFragment != null

        private fun containsDisallowedOriginChar(value: String): Boolean =
            value.any { ch -> ch.isWhitespace() || ch.code < 0x20 || ch.code == 0x7F || ch == '*' || ch == '\\' }

        private fun isValidOriginHost(host: String): Boolean {
            if (host.isBlank()) return false
            if (host.startsWith('[') && host.endsWith(']')) {
                val inner = host.substring(1, host.length - 1)
                return inner.isNotBlank() && '%' !in inner && ':' in inner
            }
            if (host.startsWith('.') || host.endsWith('.') || ".." in host) return false
            return HOST_LABEL_CHAR_REGEX.matches(host)
        }

        /** Returns `0` when no explicit port is present, `1..65535` when valid, or `null` when malformed. */
        @Suppress("ReturnCount")
        private fun parseAuthorityPort(
            rawAuthority: String,
            normalizedHost: String,
            uriPort: Int,
        ): Int? {
            if (!rawAuthority.startsWith(normalizedHost, ignoreCase = true)) return null
            if (rawAuthority.length == normalizedHost.length) {
                return if (uriPort == -1) 0 else null
            }
            if (rawAuthority[normalizedHost.length] != ':') return null
            val portStr = rawAuthority.substring(normalizedHost.length + 1)
            if (portStr.isEmpty() || portStr.startsWith('0') || !portStr.all { it in '0'..'9' }) return null
            val parsedPort = portStr.toIntOrNull() ?: return null
            if (parsedPort !in 1..MAX_PORT || parsedPort != uriPort) return null
            return parsedPort
        }
    }
}

sealed interface DatabaseConfig {
    val slowQueryMs: Long

    data class Sqlite(
        val path: String,
        val readPoolSize: Int = DEFAULT_READ_POOL_SIZE,
        override val slowQueryMs: Long = DEFAULT_SLOW_QUERY_MS,
    ) : DatabaseConfig {
        companion object {
            const val DEFAULT_READ_POOL_SIZE = 4

            fun isInMemoryPath(path: String): Boolean {
                val normalized = path.trim().lowercase()
                return normalized == ":memory:" ||
                    (normalized.startsWith("file:") && (normalized.contains("mode=memory") || normalized.contains(":memory:")))
            }
        }
    }

    data class Postgres(
        val url: String,
        val user: String,
        val password: String,
        val maxPoolSize: Int = DEFAULT_MAX_POOL_SIZE,
        val readUrl: String? = null,
        val readMaxPoolSize: Int = DEFAULT_READ_POOL_SIZE,
        val statementTimeoutMs: Int = DEFAULT_STATEMENT_TIMEOUT_MS,
        val readStatementTimeoutMs: Int = DEFAULT_READ_STATEMENT_TIMEOUT_MS,
        val brinIndexEnabled: Boolean = false,
        override val slowQueryMs: Long = DEFAULT_SLOW_QUERY_MS,
    ) : DatabaseConfig {
        override fun toString(): String =
            "Postgres(url=$url, readUrl=$readUrl, user=$user, password=***, " +
                "maxPoolSize=$maxPoolSize, readMaxPoolSize=$readMaxPoolSize, " +
                "statementTimeoutMs=$statementTimeoutMs, readStatementTimeoutMs=$readStatementTimeoutMs, " +
                "brinIndexEnabled=$brinIndexEnabled, slowQueryMs=$slowQueryMs)"

        companion object {
            const val DEFAULT_MAX_POOL_SIZE = 10
            const val DEFAULT_READ_POOL_SIZE = 10
            const val DEFAULT_STATEMENT_TIMEOUT_MS = 30_000
            const val DEFAULT_READ_STATEMENT_TIMEOUT_MS = 60_000
            const val MAX_STATEMENT_TIMEOUT_MS = 600_000
        }
    }

    companion object {
        const val DEFAULT_SLOW_QUERY_MS = 500L
        const val MIN_SLOW_QUERY_MS = 0
        const val MAX_SLOW_QUERY_MS = 60_000
    }
}

data class SecurityConfig(
    val encryptionKey: String? = null,
) {
    override fun toString(): String =
        "SecurityConfig(encryptionKey=${if (encryptionKey != null) "***" else "null"})"
}

data class PlexConfig(
    val baseUrl: String = "",
    val token: String = "",
    val pollIntervalSeconds: Int = 20,
    val requestTimeoutSeconds: Int = MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val clientIdentifier: String? = null,
    val plexTvBaseUrl: String = DEFAULT_PLEX_TV_BASE_URL,
) {
    val isStaticConfigured: Boolean
        get() = baseUrl.isNotBlank() && token.isNotBlank()

    override fun toString(): String =
        "PlexConfig(baseUrl=$baseUrl, token=***, pollIntervalSeconds=$pollIntervalSeconds, " +
            "requestTimeoutSeconds=$requestTimeoutSeconds, websocketEnabled=$websocketEnabled, " +
            "clientIdentifier=$clientIdentifier, plexTvBaseUrl=$plexTvBaseUrl)"

    companion object {
        const val DEFAULT_PLEX_TV_BASE_URL = "https://plex.tv"
    }
}

data class JellyfinConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val pollIntervalSeconds: Int = 20,
    val requestTimeoutSeconds: Int = MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val clientIdentifier: String? = null,
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank()

    override fun toString(): String =
        "JellyfinConfig(baseUrl=$baseUrl, apiKey=***, pollIntervalSeconds=$pollIntervalSeconds, " +
            "requestTimeoutSeconds=$requestTimeoutSeconds, websocketEnabled=$websocketEnabled, " +
            "clientIdentifier=$clientIdentifier)"
}

data class SessionConfig(
    val minPlayDurationSeconds: Int = 120,
    val resumeMergeWindowSeconds: Int = 120,
    val watchedThresholdPercent: Int = 85,
)

data class OidcConfig(
    val enabled: Boolean = false,
    val issuerUrl: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val redirectUri: String = "",
    val displayName: String = "SSO",
    val scopes: List<String> = DEFAULT_SCOPES,
    val groupsClaim: String = "groups",
    val adminGroups: Set<String> = emptySet(),
    val userGroups: Set<String> = emptySet(),
    val autoLinkByEmail: Boolean = true,
    val postLogoutRedirectUri: String? = null,
) {
    override fun toString(): String =
        "OidcConfig(enabled=$enabled, issuerUrl=$issuerUrl, clientId=$clientId, " +
            "clientSecret=${if (clientSecret.isNotEmpty()) "***" else ""}, redirectUri=$redirectUri, " +
            "displayName=$displayName, scopes=$scopes, groupsClaim=$groupsClaim, " +
            "adminGroups=$adminGroups, userGroups=$userGroups, autoLinkByEmail=$autoLinkByEmail, " +
            "postLogoutRedirectUri=$postLogoutRedirectUri)"

    companion object {
        val DEFAULT_SCOPES = listOf("openid", "profile", "email", "groups")
    }
}

data class AuthRateLimitConfig(
    val enabled: Boolean = true,
    val windowSeconds: Int = DEFAULT_WINDOW_SECONDS,
    val loginMaxPerIp: Int = DEFAULT_LOGIN_MAX_PER_IP,
    val loginMaxFailuresPerAccount: Int = DEFAULT_LOGIN_MAX_FAILURES_PER_ACCOUNT,
    val setupMaxPerIp: Int = DEFAULT_SETUP_MAX_PER_IP,
) {
    companion object {
        const val DEFAULT_WINDOW_SECONDS = 60
        const val MIN_WINDOW_SECONDS = 1
        const val MAX_WINDOW_SECONDS = 3_600
        const val DEFAULT_LOGIN_MAX_PER_IP = 20
        const val DEFAULT_LOGIN_MAX_FAILURES_PER_ACCOUNT = 10
        const val DEFAULT_SETUP_MAX_PER_IP = 10
        const val MIN_ATTEMPTS = 1
        const val MAX_ATTEMPTS = 10_000
    }
}

data class AuthConfig(
    val mode: AuthMode = AuthMode.LOCAL,
    val sessionSecret: String = "",
    val adminUsername: String? = null,
    val adminPassword: String? = null,
    val allowLocalLogin: Boolean = true,
    val cookieSecure: CookieSecureMode = CookieSecureMode.AUTO,
    val rateLimit: AuthRateLimitConfig = AuthRateLimitConfig(),
    val oidc: OidcConfig = OidcConfig(),
) {
    val localLoginEnabled: Boolean
        get() = mode == AuthMode.LOCAL && allowLocalLogin

    val oidcEnabled: Boolean
        get() = mode != AuthMode.NONE && oidc.enabled

    override fun toString(): String =
        "AuthConfig(mode=$mode, sessionSecret=***, adminUsername=$adminUsername, " +
            "adminPassword=${if (adminPassword != null) "***" else "null"}, " +
            "allowLocalLogin=$allowLocalLogin, cookieSecure=$cookieSecure, rateLimit=$rateLimit, oidc=$oidc)"
}

data class GuardrailsConfig(
    val transcode4kMode: GuardrailMode = GuardrailMode.DISABLED,
    val transcode4kMessage: String = DEFAULT_TRANSCODE_4K_MESSAGE,
    val pausedTimeoutMode: GuardrailMode = GuardrailMode.DISABLED,
    val pausedTimeoutMinutes: Int = DEFAULT_PAUSED_TIMEOUT_MINUTES,
    val pausedTimeoutMessage: String = DEFAULT_PAUSED_TIMEOUT_MESSAGE,
    val concurrentStreamsMode: GuardrailMode = GuardrailMode.DISABLED,
    val concurrentStreamsMax: Int = DEFAULT_CONCURRENT_STREAMS_MAX,
    val concurrentStreamsMessage: String = DEFAULT_CONCURRENT_STREAMS_MESSAGE,
) {
    companion object {
        const val DEFAULT_PAUSED_TIMEOUT_MINUTES = 30
        const val MIN_PAUSED_TIMEOUT_MINUTES = 1
        const val MAX_PAUSED_TIMEOUT_MINUTES = 1440
        const val DEFAULT_CONCURRENT_STREAMS_MAX = 2
        const val MIN_CONCURRENT_STREAMS_MAX = 1
        const val MAX_CONCURRENT_STREAMS_MAX = 50
        const val MAX_MESSAGE_LENGTH = 500
        const val DEFAULT_TRANSCODE_4K_MESSAGE =
            "4K video transcoding is disabled on this server. Please select Direct Play or a 1080p version."
        const val DEFAULT_PAUSED_TIMEOUT_MESSAGE =
            "Your stream was terminated because it remained paused for too long."
        const val DEFAULT_CONCURRENT_STREAMS_MESSAGE =
            "You have exceeded the maximum number of simultaneous streams allowed for your account."
    }
}

enum class MiruFeature(
    val displayName: String,
    val envVar: String? = null,
) {
    TAUTULLI_COMPAT("Tautulli compatibility API", "ENABLE_TAUTULLI_COMPAT_API"),
    SEERR_INTEGRATION("Seerr integration", "ENABLE_SEERR_INTEGRATION"),
    MUSIC_SERVERS("Music media servers", "ENABLE_MUSIC_SERVERS"),
    LIVE_TV_SERVERS("Live TV media servers", "ENABLE_LIVE_TV_SERVERS"),
}

data class TautulliCompatConfig(
    val enabled: Boolean = false,
)

data class SeerrIntegrationConfig(
    val enabled: Boolean = false,
)

data class IntegrationsConfig(
    val seerr: SeerrIntegrationConfig = SeerrIntegrationConfig(),
)

data class UpdateCheckConfig(
    val enabled: Boolean = true,
)

data class TelemetryConfig(
    val enabled: Boolean = true,
)

data class MetricsConfig(
    val enabled: Boolean = false,
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
) {
    companion object {
        const val DEFAULT_HOST = "0.0.0.0"
        const val DEFAULT_PORT = 9090
    }
}

data class StatsCacheConfig(
    val maxMegabytes: Int = DEFAULT_MAX_MEGABYTES,
    val ttlSeconds: Int = DEFAULT_TTL_SECONDS,
    val staleWhileRevalidateSeconds: Int = DEFAULT_STALE_WHILE_REVALIDATE_SECONDS,
) {
    companion object {
        const val DEFAULT_MAX_MEGABYTES = 16
        const val MAX_MEGABYTES = 1_024
        const val DEFAULT_TTL_SECONDS = 300
        const val MAX_TTL_SECONDS = 86_400
        const val DEFAULT_STALE_WHILE_REVALIDATE_SECONDS = 30
        const val MAX_STALE_WHILE_REVALIDATE_SECONDS = 3_600
    }
}

data class AnalyticsConfig(
    val maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
    val readAcquireTimeoutMs: Long = DEFAULT_READ_ACQUIRE_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_MAX_CONCURRENT_READS = 4
        const val MIN_MAX_CONCURRENT_READS = 1
        const val MAX_MAX_CONCURRENT_READS = 64
        const val DEFAULT_READ_ACQUIRE_TIMEOUT_MS = 5_000L
        const val MIN_READ_ACQUIRE_TIMEOUT_MS = 0
        const val MAX_READ_ACQUIRE_TIMEOUT_MS = 60_000
    }
}

data class ArtworkCacheConfig(
    val maxMegabytes: Int = DEFAULT_MAX_MEGABYTES,
    val ttlSeconds: Int = DEFAULT_TTL_SECONDS,
    val negativeTtlSeconds: Int = DEFAULT_NEGATIVE_TTL_SECONDS,
    val diskMaxMegabytes: Int = DEFAULT_DISK_MAX_MEGABYTES,
    val diskTtlSeconds: Int = DEFAULT_DISK_TTL_SECONDS,
    val diskDir: String? = null,
) {
    companion object {
        const val DEFAULT_MAX_MEGABYTES = 16
        const val MAX_MEGABYTES = 512
        const val DEFAULT_TTL_SECONDS = 86_400
        const val MIN_TTL_SECONDS = 60
        const val MAX_TTL_SECONDS = 604_800
        const val DEFAULT_NEGATIVE_TTL_SECONDS = 300
        const val MAX_NEGATIVE_TTL_SECONDS = 3_600
        const val DEFAULT_DISK_MAX_MEGABYTES = 128
        const val MAX_DISK_MAX_MEGABYTES = 4_096
        const val DEFAULT_DISK_TTL_SECONDS = 604_800
        const val MIN_DISK_TTL_SECONDS = 60
        const val MAX_DISK_TTL_SECONDS = 2_592_000
    }
}

data class TautulliImportConfig(
    val maxUploadBytes: Long = DEFAULT_MAX_UPLOAD_BYTES,
    val tmpDir: String? = null,
) {
    companion object {
        const val DEFAULT_MAX_UPLOAD_BYTES: Long = 1_073_741_824L
        const val MIN_MAX_UPLOAD_BYTES: Long = 1_048_576L
        const val MAX_MAX_UPLOAD_BYTES: Long = 4_294_967_296L
    }
}

@Suppress("LongParameterList")
data class BackupS3Config(
    val enabled: Boolean = false,
    val endpoint: String? = null,
    val region: String = DEFAULT_REGION,
    val bucket: String? = null,
    val prefix: String = DEFAULT_PREFIX,
    val accessKeyId: String? = null,
    val secretAccessKey: String? = null,
    val forcePathStyle: Boolean = false,
    val storageMode: BackupS3StorageMode = BackupS3StorageMode.MIRROR,
    val clientEncryption: Boolean = false,
    val encryptionKey: String? = null,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
) {
    /**
     * True when any S3 target setting is declared via environment variables/HOCON, making S3
     * configuration read-only in the Admin UI (matching declarative `MEDIA_SERVER_*` precedence).
     */
    val isEnvManaged: Boolean
        get() =
            enabled ||
                !endpoint.isNullOrBlank() ||
                !bucket.isNullOrBlank() ||
                !accessKeyId.isNullOrBlank() ||
                !secretAccessKey.isNullOrBlank()

    override fun toString(): String =
        "BackupS3Config(enabled=$enabled, endpoint=$endpoint, region=$region, bucket=$bucket, " +
            "prefix=$prefix, accessKeyId=${if (accessKeyId != null) "***" else "null"}, " +
            "secretAccessKey=${if (secretAccessKey != null) "***" else "null"}, " +
            "forcePathStyle=$forcePathStyle, storageMode=$storageMode, clientEncryption=$clientEncryption, " +
            "encryptionKey=${if (encryptionKey != null) "***" else "null"}, " +
            "retentionCount=$retentionCount, retentionDays=$retentionDays)"

    companion object {
        const val DEFAULT_REGION = "us-east-1"
        const val DEFAULT_PREFIX = "miru/backups/"
    }
}

data class BackupConfig(
    val dir: String? = null,
    val autoEnabled: Boolean = true,
    val scheduleCron: String = DEFAULT_SCHEDULE_CRON,
    val retentionCount: Int = DEFAULT_RETENTION_COUNT,
    val retentionDays: Int = DEFAULT_RETENTION_DAYS,
    val s3: BackupS3Config = BackupS3Config(),
) {
    companion object {
        const val DEFAULT_SCHEDULE_CRON = "0 3 * * *"
        const val DEFAULT_RETENTION_COUNT = 7
        const val MIN_RETENTION_COUNT = 0
        const val MAX_RETENTION_COUNT = 365
        const val DEFAULT_RETENTION_DAYS = 30
        const val MIN_RETENTION_DAYS = 0
        const val MAX_RETENTION_DAYS = 3_650
    }
}

data class LeaderElectionConfig(
    val enabled: Boolean = false,
    val lockKey: Long = DEFAULT_LOCK_KEY,
    val retryIntervalSeconds: Int = DEFAULT_RETRY_INTERVAL_SECONDS,
    val healthCheckIntervalSeconds: Int = DEFAULT_HEALTH_CHECK_INTERVAL_SECONDS,
) {
    companion object {
        /** Deterministic 64-bit PostgreSQL advisory lock key (ASCII "MIRULEAD"). */
        const val DEFAULT_LOCK_KEY: Long = 0x4D495255_4C454144L
        const val DEFAULT_RETRY_INTERVAL_SECONDS = 1
        const val MIN_RETRY_INTERVAL_SECONDS = 1
        const val MAX_RETRY_INTERVAL_SECONDS = 60
        const val DEFAULT_HEALTH_CHECK_INTERVAL_SECONDS = 5
        const val MIN_HEALTH_CHECK_INTERVAL_SECONDS = 1
        const val MAX_HEALTH_CHECK_INTERVAL_SECONDS = 60
    }
}

data class AppConfig(
    val server: ServerConfig,
    val database: DatabaseConfig,
    val session: SessionConfig,
    val auth: AuthConfig,
    val mediaServers: MediaServersConfig = MediaServersConfig(),
    val security: SecurityConfig = SecurityConfig(),
    val guardrails: GuardrailsConfig = GuardrailsConfig(),
    val tautulliCompat: TautulliCompatConfig = TautulliCompatConfig(),
    val integrations: IntegrationsConfig = IntegrationsConfig(),
    val metrics: MetricsConfig = MetricsConfig(),
    val statsCache: StatsCacheConfig = StatsCacheConfig(),
    val analytics: AnalyticsConfig = AnalyticsConfig(),
    val artworkCache: ArtworkCacheConfig = ArtworkCacheConfig(),
    val tautulliImport: TautulliImportConfig = TautulliImportConfig(),
    val backup: BackupConfig = BackupConfig(),
    val leaderElection: LeaderElectionConfig = LeaderElectionConfig(),
    val updateCheck: UpdateCheckConfig = UpdateCheckConfig(),
    val telemetry: TelemetryConfig = TelemetryConfig(),
) {
    fun enabledFeatures(): Set<MiruFeature> =
        buildSet {
            if (tautulliCompat.enabled) add(MiruFeature.TAUTULLI_COMPAT)
            if (integrations.seerr.enabled) add(MiruFeature.SEERR_INTEGRATION)
            if (mediaServers.features.musicServers) add(MiruFeature.MUSIC_SERVERS)
            if (mediaServers.features.liveTvServers) add(MiruFeature.LIVE_TV_SERVERS)
        }
}

private val stagingDirLogger = LoggerFactory.getLogger("app.hononeko.miru.config.TautulliImportStaging")

/**
 * Resolves the staging directory for chunked Tautulli database uploads.
 *
 * Explicit `TAUTULLI_IMPORT_TMP_DIR` wins; otherwise file-backed SQLite deployments stage under
 * `<sqliteParent>/.miru-import-tmp` (typically the persistent `/data` PVC rather than Kubernetes's
 * 512 MiB `/tmp` emptyDir), falling back to `<java.io.tmpdir>/miru-import-tmp` if unavailable or
 * when running against PostgreSQL or an in-memory SQLite database.
 */
fun resolveTautulliImportStagingDir(config: AppConfig): Path {
    val configured = config.tautulliImport.tmpDir?.trim()?.takeIf { it.isNotEmpty() }
    if (configured != null) {
        return Path.of(configured)
    }

    val fallback = Path.of(System.getProperty("java.io.tmpdir")).resolve("miru-import-tmp")
    val sqliteDb = config.database as? DatabaseConfig.Sqlite ?: return fallback
    val trimmedPath = sqliteDb.path.trim()
    if (DatabaseConfig.Sqlite.isInMemoryPath(trimmedPath) || trimmedPath.lowercase().startsWith("file:")) {
        return fallback
    }

    val parent = Path.of(trimmedPath).toAbsolutePath().normalize().parent ?: return fallback
    val candidate = parent.resolve(".miru-import-tmp")
    return runCatching {
        Files.createDirectories(candidate)
        check(Files.isDirectory(candidate) && Files.isWritable(candidate)) {
            "Staging directory is not writable: $candidate"
        }
        val probe = Files.createTempFile(candidate, ".write-probe-", ".tmp")
        Files.deleteIfExists(probe)
        candidate
    }.getOrElse { ex ->
        stagingDirLogger.warn(
            "Unable to use SQLite staging directory '{}', falling back to '{}': {}",
            candidate,
            fallback,
            ex.message ?: ex::class.simpleName,
        )
        fallback
    }
}

private val artworkCacheDirLogger = LoggerFactory.getLogger("app.hononeko.miru.config.ArtworkDiskCacheDir")
private const val TMPFS_FILESYSTEM_TYPE = "tmpfs"
private val OWNER_ONLY_DIR_ATTR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
private val OWNER_ONLY_FILE_ATTR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

/**
 * Resolves the directory used for Miru's L2 bounded disk artwork cache.
 *
 * Returns `null` when `ARTWORK_CACHE_DISK_MAX_MB == 0` or when no writable non-`tmpfs` directory
 * can be found (preventing unreclaimable `shmem` cgroup OOMs on Docker Compose PostgreSQL setups
 * with `read_only: true` and `tmpfs: /tmp`, and avoiding shared system temp directories).
 */
fun resolveArtworkDiskCacheDir(
    config: AppConfig,
    fileStoreTypeResolver: (Path) -> String? = ::defaultFileStoreType,
    defaultDataDir: Path = Path.of("/data"),
): Path? {
    if (config.artworkCache.diskMaxMegabytes <= 0) {
        return null
    }

    val explicit = config.artworkCache.diskDir?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) {
        val explicitPath = Path.of(explicit).toAbsolutePath().normalize()
        if (isTmpfsMount(explicitPath, fileStoreTypeResolver)) {
            artworkCacheDirLogger.warn(
                "ARTWORK_CACHE_DISK_DIR '{}' is mounted on tmpfs (RAM-backed shmem); " +
                    "cached artwork will count toward container memory limits",
                explicitPath,
            )
        }
        return explicitPath
    }

    val sqliteDb = config.database as? DatabaseConfig.Sqlite
    if (sqliteDb != null) {
        val trimmed = sqliteDb.path.trim()
        if (!DatabaseConfig.Sqlite.isInMemoryPath(trimmed) && !trimmed.lowercase().startsWith("file:")) {
            val parent = Path.of(trimmed).toAbsolutePath().normalize().parent
            if (parent != null) {
                val sqliteCacheDir = parent.resolve("cache").resolve("artwork")
                if (canUseNonTmpfsCacheDir(sqliteCacheDir, fileStoreTypeResolver)) {
                    return sqliteCacheDir
                }
            }
        }
    }

    // PostgreSQL (or in-memory SQLite): prefer K8s disk-backed /data emptyDir so /tmp stays free
    // for Tautulli DB staging; never auto-default to tmpfs or the shared system temp directory.
    val defaultDataCandidate = defaultDataDir.toAbsolutePath().normalize().resolve("cache").resolve("artwork")
    if (canUseNonTmpfsCacheDir(defaultDataCandidate, fileStoreTypeResolver)) {
        return defaultDataCandidate
    }

    artworkCacheDirLogger.info(
        "Artwork disk cache disabled: no writable non-tmpfs directory found (set ARTWORK_CACHE_DISK_DIR to enable)",
    )
    return null
}

private fun defaultFileStoreType(path: Path): String? =
    try {
        val probe = nearestExistingAncestor(path) ?: return null
        Files.getFileStore(probe).type()
    } catch (_: Exception) {
        null
    }

private fun nearestExistingAncestor(path: Path): Path? {
    var current: Path? = path.toAbsolutePath().normalize()
    while (current != null && !Files.exists(current)) {
        current = current.parent
    }
    return current
}

private fun isTmpfsMount(
    path: Path,
    fileStoreTypeResolver: (Path) -> String?,
): Boolean = fileStoreTypeResolver(path)?.equals(TMPFS_FILESYSTEM_TYPE, ignoreCase = true) == true

private fun canUseNonTmpfsCacheDir(
    candidate: Path,
    fileStoreTypeResolver: (Path) -> String?,
): Boolean {
    if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
        return false
    }
    return try {
        try {
            Files.createDirectories(candidate, OWNER_ONLY_DIR_ATTR)
        } catch (_: UnsupportedOperationException) {
            Files.createDirectories(candidate)
        }
        if (!Files.isDirectory(candidate) || !Files.isWritable(candidate)) {
            return false
        }
        if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
            return false
        }
        val probe =
            try {
                Files.createTempFile(candidate, ".write-probe-", ".tmp", OWNER_ONLY_FILE_ATTR)
            } catch (_: UnsupportedOperationException) {
                Files.createTempFile(candidate, ".write-probe-", ".tmp")
            }
        Files.deleteIfExists(probe)
        true
    } catch (_: Exception) {
        false
    }
}

private val backupDirLogger = LoggerFactory.getLogger("app.hononeko.miru.config.BackupDir")

sealed interface BackupDirResolution {
    data class Available(
        val directory: Path,
        val sqlitePath: Path,
    ) : BackupDirResolution

    data class Unsupported(
        val dialect: String,
        val reason: String,
    ) : BackupDirResolution

    data class Unavailable(
        val dialect: String,
        val reason: String,
    ) : BackupDirResolution
}

/**
 * Resolves and validates the local storage directory for SQLite hot backups.
 *
 * Returns [BackupDirResolution.Unsupported] on PostgreSQL and in-memory / URI SQLite databases.
 * On file-backed SQLite, defaults to `<sqliteParent>/backups` (overridable via `BACKUP_DIR`),
 * enforces the non-`tmpfs` safeguard (preventing container `shmem` cgroup OOM kills on
 * `read_only: true` deployments), creates the directory with POSIX `0700`, and probes writability
 * with POSIX `0600`.
 */
@Suppress("ReturnCount")
fun resolveBackupDir(
    config: AppConfig,
    fileStoreTypeResolver: (Path) -> String? = ::defaultFileStoreType,
): BackupDirResolution {
    val sqliteDb =
        config.database as? DatabaseConfig.Sqlite
            ?: return BackupDirResolution.Unsupported(
                dialect = "postgres",
                reason =
                    "Built-in backups are only available for file-backed SQLite databases. " +
                        "For PostgreSQL, use pg_dump --format=custom, CloudNativePG Backup/ScheduledBackup, " +
                        "or managed database snapshots.",
            )

    val trimmedSqlitePath = sqliteDb.path.trim()
    if (DatabaseConfig.Sqlite.isInMemoryPath(trimmedSqlitePath) || trimmedSqlitePath.lowercase().startsWith("file:")) {
        return BackupDirResolution.Unsupported(
            dialect = "sqlite",
            reason = "Built-in backups require a file-backed SQLite database path (in-memory and URI databases are not supported).",
        )
    }

    val sqlitePath = Path.of(trimmedSqlitePath).toAbsolutePath().normalize()
    val explicit = config.backup.dir?.trim()?.takeIf { it.isNotEmpty() }
    val candidate =
        if (explicit != null) {
            Path.of(explicit).toAbsolutePath().normalize()
        } else {
            val parent =
                sqlitePath.parent
                    ?: return BackupDirResolution.Unavailable(
                        dialect = "sqlite",
                        reason = "Unable to resolve parent directory for SQLite database path.",
                    )
            parent.resolve("backups")
        }

    if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
        val reason =
            "Backup directory '$candidate' is mounted on tmpfs (RAM-backed shmem). " +
                "Configure BACKUP_DIR on persistent disk storage to avoid container OOM kills and backup loss."
        backupDirLogger.warn(reason)
        return BackupDirResolution.Unavailable(dialect = "sqlite", reason = reason)
    }

    return Either
        .catch {
            try {
                Files.createDirectories(candidate, OWNER_ONLY_DIR_ATTR)
            } catch (_: UnsupportedOperationException) {
                Files.createDirectories(candidate)
            }
            if (!Files.isDirectory(candidate) || !Files.isWritable(candidate)) {
                return BackupDirResolution.Unavailable(
                    dialect = "sqlite",
                    reason = "Backup directory '$candidate' is not writable.",
                )
            }
            if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
                return BackupDirResolution.Unavailable(
                    dialect = "sqlite",
                    reason =
                        "Backup directory '$candidate' is mounted on tmpfs (RAM-backed shmem). " +
                            "Configure BACKUP_DIR on persistent disk storage.",
                )
            }
            val probe =
                try {
                    Files.createTempFile(candidate, ".write-probe-", ".tmp", OWNER_ONLY_FILE_ATTR)
                } catch (_: UnsupportedOperationException) {
                    Files.createTempFile(candidate, ".write-probe-", ".tmp")
                }
            Files.deleteIfExists(probe)
            BackupDirResolution.Available(directory = candidate, sqlitePath = sqlitePath)
        }.fold(
            ifLeft = { ex ->
                val detail = ex.message ?: ex::class.simpleName ?: "unexpected error"
                backupDirLogger.warn("Backup directory '{}' is unavailable: {}", candidate, detail)
                BackupDirResolution.Unavailable(
                    dialect = "sqlite",
                    reason = "Backup directory '$candidate' is not writable: $detail",
                )
            },
            ifRight = { it },
        )
}

data class DatabaseAndSessionConfig(
    val database: DatabaseConfig,
    val session: SessionConfig,
)

@Suppress("TooManyFunctions")
object AppConfigLoader {
    private const val MIN_SESSION_SECRET_LENGTH = 32
    private const val MAX_PORT = 65_535
    private const val MAX_PERCENT = 100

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
            val metrics = parseMetricsConfig(get, errors)
            val statsCache = parseStatsCacheConfig(get, errors)
            val analytics = parseAnalyticsConfig(get, errors)
            val artworkCache = parseArtworkCacheConfig(get, errors)
            val tautulliImport = parseTautulliImportConfig(get, errors)
            val backup = parseBackupConfig(get, security, errors)
            val leaderElection = parseLeaderElectionConfig(get, database, errors)
            val updateCheck = parseUpdateCheckConfig(get, errors)
            val telemetry = parseTelemetryConfig(get, errors)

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
                metrics = metrics,
                statsCache = statsCache,
                analytics = analytics,
                artworkCache = artworkCache,
                tautulliImport = tautulliImport,
                backup = backup,
                leaderElection = leaderElection,
                updateCheck = updateCheck,
                telemetry = telemetry,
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

    private fun configLookup(
        env: Map<String, String>,
        hocon: ConfigSource?,
    ): (String, String, String?) -> String? =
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
        get: (String, String, String?) -> String?,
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
        val trustProxyRaw = get("MIRU_TRUST_PROXY_HEADERS", "miru.server.trustProxyHeaders", null) ?: "false"
        val trustProxyHeaders = trustProxyRaw.toBooleanStrictOrNull()
        if (trustProxyHeaders == null) {
            errors["MIRU_TRUST_PROXY_HEADERS"] = "must be 'true' or 'false'"
        }

        return ServerConfig(
            host = host,
            port = port ?: 8080,
            corsAllowedOrigins = origins,
            staticWebDir = staticWebDir,
            trustProxyHeaders = trustProxyHeaders ?: false,
        )
    }

    private fun parseDatabaseConfig(
        get: (String, String, String?) -> String?,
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
            "sqlite" -> {
                val path = get("SQLITE_PATH", "miru.database.sqlite.path", null) ?: "./data/miru.db"
                val readPoolRaw =
                    get("SQLITE_READ_POOL_SIZE", "miru.database.sqlite.readPoolSize", null)
                        ?: DatabaseConfig.Sqlite.DEFAULT_READ_POOL_SIZE.toString()
                val readPoolSize = readPoolRaw.toIntOrNull()
                validateSqlitePath(path)?.let { errors["SQLITE_PATH"] = it }
                if (readPoolSize == null || readPoolSize < 1) {
                    errors["SQLITE_READ_POOL_SIZE"] = "must be an integer >= 1"
                }
                DatabaseConfig.Sqlite(
                    path = path,
                    readPoolSize = readPoolSize ?: DatabaseConfig.Sqlite.DEFAULT_READ_POOL_SIZE,
                    slowQueryMs = slowQueryMs,
                )
            }

            "postgres", "postgresql" -> {
                val url = get("DATABASE_URL", "miru.database.postgres.url", null).orEmpty()
                val readUrl = get("DATABASE_READ_URL", "miru.database.postgres.readUrl", null)
                val user = get("DATABASE_USER", "miru.database.postgres.user", null).orEmpty()
                val password = get("DATABASE_PASSWORD", "miru.database.postgres.password", null).orEmpty()
                val maxPoolRaw =
                    get("DATABASE_MAX_POOL_SIZE", "miru.database.postgres.maxPoolSize", null)
                        ?: DatabaseConfig.Postgres.DEFAULT_MAX_POOL_SIZE.toString()
                val maxPool = maxPoolRaw.toIntOrNull()
                val readMaxPoolRaw =
                    get("DATABASE_READ_MAX_POOL_SIZE", "miru.database.postgres.readMaxPoolSize", null)
                        ?: DatabaseConfig.Postgres.DEFAULT_READ_POOL_SIZE.toString()
                val readMaxPool = readMaxPoolRaw.toIntOrNull()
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
                val brinRaw = get("DATABASE_PG_BRIN_ENABLED", "miru.database.postgres.brinIndexEnabled", null) ?: "false"
                val brinIndexEnabled = brinRaw.toBooleanStrictOrNull()
                if (brinIndexEnabled == null) {
                    errors["DATABASE_PG_BRIN_ENABLED"] = "must be 'true' or 'false'"
                }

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
                if (maxPool == null || maxPool < 1) {
                    errors["DATABASE_MAX_POOL_SIZE"] = "must be an integer >= 1"
                }
                if (readMaxPool == null || readMaxPool < 1) {
                    errors["DATABASE_READ_MAX_POOL_SIZE"] = "must be an integer >= 1"
                }

                DatabaseConfig.Postgres(
                    url = url,
                    user = user,
                    password = password,
                    maxPoolSize = maxPool ?: DatabaseConfig.Postgres.DEFAULT_MAX_POOL_SIZE,
                    readUrl = readUrl,
                    readMaxPoolSize = readMaxPool ?: DatabaseConfig.Postgres.DEFAULT_READ_POOL_SIZE,
                    statementTimeoutMs = statementTimeoutMs,
                    readStatementTimeoutMs = readStatementTimeoutMs,
                    brinIndexEnabled = brinIndexEnabled ?: false,
                    slowQueryMs = slowQueryMs,
                )
            }

            else -> {
                errors["DB_ENGINE"] = "must be 'sqlite' or 'postgres', got '$engine'"
                DatabaseConfig.Sqlite(path = "./data/miru.db")
            }
        }
    }

    private fun parseSecurityConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): SecurityConfig {
        val encryptionKey = get("MIRU_ENCRYPTION_KEY", "miru.security.encryptionKey", null)
        if (encryptionKey != null && encryptionKey.length < CredentialCrypto.MIN_KEY_LENGTH) {
            errors["MIRU_ENCRYPTION_KEY"] = "must be at least ${CredentialCrypto.MIN_KEY_LENGTH} characters when set"
        }
        return SecurityConfig(encryptionKey = encryptionKey)
    }

    private fun parseTautulliCompatConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): TautulliCompatConfig {
        val enabledRaw = get("ENABLE_TAUTULLI_COMPAT_API", "miru.tautulliCompat.enabled", null) ?: "false"
        val enabled = enabledRaw.toBooleanStrictOrNull()
        if (enabled == null) {
            errors["ENABLE_TAUTULLI_COMPAT_API"] = "must be 'true' or 'false'"
        }
        return TautulliCompatConfig(enabled = enabled ?: false)
    }

    private fun parseIntegrationsConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): IntegrationsConfig {
        val seerrEnabled =
            parseBooleanFlag(
                envKey = "ENABLE_SEERR_INTEGRATION",
                hoconPath = "miru.integrations.seerr.enabled",
                default = false,
                get = get,
                errors = errors,
            )
        return IntegrationsConfig(
            seerr = SeerrIntegrationConfig(enabled = seerrEnabled),
        )
    }

    private fun parseUpdateCheckConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): UpdateCheckConfig {
        val enabledRaw = get("UPDATE_CHECK_ENABLED", "miru.updateCheck.enabled", null) ?: "true"
        val enabled = enabledRaw.toBooleanStrictOrNull()
        if (enabled == null) {
            errors["UPDATE_CHECK_ENABLED"] = "must be 'true' or 'false'"
        }
        return UpdateCheckConfig(enabled = enabled ?: true)
    }

    private fun parseTelemetryConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): TelemetryConfig {
        val enabledRaw = get("TELEMETRY_ENABLED", "miru.telemetry.enabled", null) ?: "true"
        val enabled = enabledRaw.toBooleanStrictOrNull()
        if (enabled == null) {
            errors["TELEMETRY_ENABLED"] = "must be 'true' or 'false'"
        }
        val dntRaw = get("DO_NOT_TRACK", "miru.telemetry.doNotTrack", null)
        val doNotTrack = dntRaw != null && (dntRaw == "1" || dntRaw.equals("true", ignoreCase = true))
        return TelemetryConfig(enabled = (enabled ?: true) && !doNotTrack)
    }

    private fun parseMetricsConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): MetricsConfig {
        val enabledRaw = get("METRICS_ENABLED", "miru.metrics.enabled", null) ?: "false"
        val enabled = enabledRaw.toBooleanStrictOrNull()
        if (enabled == null) {
            errors["METRICS_ENABLED"] = "must be 'true' or 'false'"
        }

        val host = get("METRICS_HOST", "miru.metrics.host", null) ?: MetricsConfig.DEFAULT_HOST
        val portRaw = get("METRICS_PORT", "miru.metrics.port", null) ?: MetricsConfig.DEFAULT_PORT.toString()
        val port = portRaw.toIntOrNull()
        if (port == null || port !in 1..MAX_PORT) {
            errors["METRICS_PORT"] = "must be an integer between 1 and $MAX_PORT"
        }

        return MetricsConfig(
            enabled = enabled ?: false,
            host = host,
            port = port ?: MetricsConfig.DEFAULT_PORT,
        )
    }

    private fun parseStatsCacheConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): StatsCacheConfig {
        val maxRaw =
            get("STATS_CACHE_MAX_MB", "miru.statsCache.maxMb", null)
                ?: StatsCacheConfig.DEFAULT_MAX_MEGABYTES.toString()
        val maxMegabytes = maxRaw.toIntOrNull()
        if (maxMegabytes == null || maxMegabytes !in 0..StatsCacheConfig.MAX_MEGABYTES) {
            errors["STATS_CACHE_MAX_MB"] = "must be an integer between 0 and ${StatsCacheConfig.MAX_MEGABYTES}"
        }

        val ttlRaw =
            get("STATS_CACHE_TTL_SECONDS", "miru.statsCache.ttlSeconds", null)
                ?: StatsCacheConfig.DEFAULT_TTL_SECONDS.toString()
        val ttlSeconds = ttlRaw.toIntOrNull()
        if (ttlSeconds == null || ttlSeconds !in 1..StatsCacheConfig.MAX_TTL_SECONDS) {
            errors["STATS_CACHE_TTL_SECONDS"] = "must be an integer between 1 and ${StatsCacheConfig.MAX_TTL_SECONDS}"
        }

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
            maxMegabytes = maxMegabytes ?: StatsCacheConfig.DEFAULT_MAX_MEGABYTES,
            ttlSeconds = ttlSeconds ?: StatsCacheConfig.DEFAULT_TTL_SECONDS,
            staleWhileRevalidateSeconds = staleWhileRevalidateSeconds,
        )
    }

    private fun parseAnalyticsConfig(
        get: (String, String, String?) -> String?,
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
        get: (String, String, String?) -> String?,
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
        return ArtworkCacheConfig(
            maxMegabytes = maxMegabytes,
            ttlSeconds = ttlSeconds,
            negativeTtlSeconds = negativeTtlSeconds,
            diskMaxMegabytes = diskMaxMegabytes,
            diskTtlSeconds = diskTtlSeconds,
            diskDir = diskDir,
        )
    }

    private fun parseTautulliImportConfig(
        get: (String, String, String?) -> String?,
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
        get: (String, String, String?) -> String?,
        database: DatabaseConfig,
        errors: MutableMap<String, String>,
    ): LeaderElectionConfig {
        val enabledRaw = get("LEADER_ELECTION_ENABLED", "miru.leaderElection.enabled", null) ?: "false"
        val enabled = enabledRaw.toBooleanStrictOrNull()
        if (enabled == null) {
            errors["LEADER_ELECTION_ENABLED"] = "must be 'true' or 'false'"
        }
        val effectiveEnabled = enabled ?: false
        if (effectiveEnabled && database !is DatabaseConfig.Postgres) {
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
            enabled = effectiveEnabled,
            lockKey = lockKey,
            retryIntervalSeconds = retryIntervalSeconds,
            healthCheckIntervalSeconds = healthCheckIntervalSeconds,
        )
    }

    private fun parseSessionConfig(
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): SessionConfig {
        val minPlayRaw = get("MIN_PLAY_DURATION_SECONDS", "miru.session.minPlayDurationSeconds", null) ?: "120"
        val minPlay = minPlayRaw.toIntOrNull()
        if (minPlay == null || minPlay < 0) {
            errors["MIN_PLAY_DURATION_SECONDS"] = "must be an integer >= 0"
        }

        val mergeRaw = get("RESUME_MERGE_WINDOW_SECONDS", "miru.session.resumeMergeWindowSeconds", null) ?: "120"
        val mergeWindow = mergeRaw.toIntOrNull()
        if (mergeWindow == null || mergeWindow < 0) {
            errors["RESUME_MERGE_WINDOW_SECONDS"] = "must be an integer >= 0"
        }

        val thresholdRaw = get("WATCHED_THRESHOLD_PERCENT", "miru.session.watchedThresholdPercent", null) ?: "85"
        val threshold = thresholdRaw.toIntOrNull()
        if (threshold == null || threshold !in 1..MAX_PERCENT) {
            errors["WATCHED_THRESHOLD_PERCENT"] = "must be an integer between 1 and $MAX_PERCENT"
        }

        return SessionConfig(
            minPlayDurationSeconds = minPlay ?: 120,
            resumeMergeWindowSeconds = mergeWindow ?: 120,
            watchedThresholdPercent = threshold ?: 85,
        )
    }

    private fun parseAuthConfig(
        get: (String, String, String?) -> String?,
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

        val allowLocalRaw = get("AUTH_ALLOW_LOCAL_LOGIN", "miru.auth.allowLocalLogin", null) ?: "true"
        val allowLocalLogin = allowLocalRaw.toBooleanStrictOrNull()
        if (allowLocalLogin == null) {
            errors["AUTH_ALLOW_LOCAL_LOGIN"] = "must be 'true' or 'false'"
        }

        val sessionSecret = get("AUTH_SESSION_SECRET", "miru.auth.sessionSecret", null).orEmpty()
        if (mode != AuthMode.NONE && sessionSecret.length < MIN_SESSION_SECRET_LENGTH) {
            errors["AUTH_SESSION_SECRET"] = "must be at least $MIN_SESSION_SECRET_LENGTH characters when AUTH_MODE != none"
        }

        val adminUsername = get("MIRU_ADMIN_USERNAME", "miru.auth.adminUsername", null)
        val adminPassword = get("MIRU_ADMIN_PASSWORD", "miru.auth.adminPassword", null)

        if (adminUsername != null && adminPassword == null) {
            errors["MIRU_ADMIN_PASSWORD"] = "is required when MIRU_ADMIN_USERNAME is set"
        } else if (adminPassword != null && adminUsername == null) {
            errors["MIRU_ADMIN_USERNAME"] = "is required when MIRU_ADMIN_PASSWORD is set"
        } else if (adminPassword != null) {
            PasswordPolicy.validationError(adminPassword)?.let { message ->
                errors["MIRU_ADMIN_PASSWORD"] = message
            }
        }

        val oidc = parseOidcConfig(mode = mode, get = get, errors = errors)
        val cookieSecure = parseCookieSecureMode(get = get, errors = errors)
        val rateLimit = parseAuthRateLimitConfig(get = get, errors = errors)
        val effectiveAllowLocal = allowLocalLogin ?: true
        val localLoginEnabled = mode == AuthMode.LOCAL && effectiveAllowLocal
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
            allowLocalLogin = effectiveAllowLocal,
            cookieSecure = cookieSecure,
            rateLimit = rateLimit,
            oidc = oidc,
        )
    }

    private fun parseCookieSecureMode(
        get: (String, String, String?) -> String?,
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
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): AuthRateLimitConfig {
        val enabledRaw = get("AUTH_RATE_LIMIT_ENABLED", "miru.auth.rateLimit.enabled", null) ?: "true"
        val enabled = enabledRaw.toBooleanStrictOrNull()
        if (enabled == null) {
            errors["AUTH_RATE_LIMIT_ENABLED"] = "must be 'true' or 'false'"
        }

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
            enabled = enabled ?: true,
            windowSeconds = windowSeconds,
            loginMaxPerIp = loginMaxPerIp,
            loginMaxFailuresPerAccount = loginMaxFailuresPerAccount,
            setupMaxPerIp = setupMaxPerIp,
        )
    }

    private fun parseBoundedInt(
        envKey: String,
        hoconPath: String,
        default: Int,
        min: Int,
        max: Int,
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): Int {
        val raw = get(envKey, hoconPath, null) ?: return default
        val parsed = raw.toIntOrNull()
        if (parsed == null || parsed !in min..max) {
            errors[envKey] = "must be an integer between $min and $max"
            return default
        }
        return parsed
    }

    private fun parseOidcConfig(
        mode: AuthMode,
        get: (String, String, String?) -> String?,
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

        val autoLinkRaw = get("OIDC_AUTO_LINK_BY_EMAIL", "miru.auth.oidc.autoLinkByEmail", null) ?: "true"
        val autoLinkByEmail = autoLinkRaw.toBooleanStrictOrNull()
        if (autoLinkByEmail == null) {
            errors["OIDC_AUTO_LINK_BY_EMAIL"] = "must be 'true' or 'false'"
        }

        val postLogoutRedirectUri = get("OIDC_POST_LOGOUT_REDIRECT_URI", "miru.auth.oidc.postLogoutRedirectUri", null)
        if (postLogoutRedirectUri != null && !isValidHttpUrl(postLogoutRedirectUri)) {
            errors["OIDC_POST_LOGOUT_REDIRECT_URI"] = "must be a valid http:// or https:// URL"
        }

        if (mode != AuthMode.NONE && enabled) {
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
            autoLinkByEmail = autoLinkByEmail ?: true,
            postLogoutRedirectUri = postLogoutRedirectUri,
        )
    }

    private fun parseCsvSet(raw: String?): Set<String> =
        raw
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun parseBackupConfig(
        get: (String, String, String?) -> String?,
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

        val autoEnabledRaw = get("BACKUP_AUTO_ENABLED", "miru.backup.autoEnabled", null) ?: "true"
        val autoEnabled =
            autoEnabledRaw.toBooleanStrictOrNull().also { parsed ->
                if (parsed == null) {
                    errors["BACKUP_AUTO_ENABLED"] = "must be 'true' or 'false'"
                }
            } ?: true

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

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun parseBackupS3Config(
        get: (String, String, String?) -> String?,
        security: SecurityConfig,
        errors: MutableMap<String, String>,
    ): BackupS3Config {
        val enabled = parseBooleanFlag("BACKUP_S3_ENABLED", "miru.backup.s3.enabled", false, get, errors)
        val rawEndpoint = get("BACKUP_S3_ENDPOINT", "miru.backup.s3.endpoint", null)
        val endpoint =
            if (rawEndpoint != null) {
                S3EndpointUrlSafety.validateEndpoint(rawEndpoint).fold(
                    ifLeft = { err ->
                        errors["BACKUP_S3_ENDPOINT"] = err.fieldErrors["endpoint"] ?: err.message
                        null
                    },
                    ifRight = { it },
                )
            } else {
                null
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

        val rawBucket = get("BACKUP_S3_BUCKET", "miru.backup.s3.bucket", null)
        val bucket =
            if (rawBucket != null) {
                S3EndpointUrlSafety.validateBucket(rawBucket).fold(
                    ifLeft = { err ->
                        errors["BACKUP_S3_BUCKET"] = err.fieldErrors["bucket"] ?: err.message
                        null
                    },
                    ifRight = { it },
                )
            } else {
                null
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
        val storageModeRaw = get("BACKUP_S3_STORAGE_MODE", "miru.backup.s3.storageMode", null)
        val storageMode =
            if (storageModeRaw == null) {
                BackupS3StorageMode.MIRROR
            } else {
                BackupS3StorageMode.fromWireOrNull(storageModeRaw).also { parsed ->
                    if (parsed == null) {
                        errors["BACKUP_S3_STORAGE_MODE"] = "must be 'mirror' or 'upload_only', got '$storageModeRaw'"
                    }
                } ?: BackupS3StorageMode.MIRROR
            }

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

    private fun parseBooleanFlag(
        envKey: String,
        hoconPath: String,
        default: Boolean,
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): Boolean {
        val raw = get(envKey, hoconPath, null) ?: return default
        return raw.toBooleanStrictOrNull().also { parsed ->
            if (parsed == null) {
                errors[envKey] = "must be 'true' or 'false'"
            }
        } ?: default
    }

    private fun parseOptionalBoundedInt(
        envKey: String,
        hoconPath: String,
        min: Int,
        max: Int,
        get: (String, String, String?) -> String?,
        errors: MutableMap<String, String>,
    ): Int? {
        val raw = get(envKey, hoconPath, null) ?: return null
        val parsed = raw.toIntOrNull()
        if (parsed == null || parsed !in min..max) {
            errors[envKey] = "must be an integer between $min and $max"
            return null
        }
        return parsed
    }

    private fun parseGuardrailsConfig(
        get: (String, String, String?) -> String?,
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
        val pausedMinutesRaw =
            get("GUARDRAIL_PAUSED_TIMEOUT_MINUTES", "miru.guardrails.pausedTimeout.minutes", null)
                ?: GuardrailsConfig.DEFAULT_PAUSED_TIMEOUT_MINUTES.toString()
        val pausedMinutes = pausedMinutesRaw.toIntOrNull()
        if (
            pausedMinutes == null ||
            pausedMinutes !in GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES..GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES
        ) {
            errors["GUARDRAIL_PAUSED_TIMEOUT_MINUTES"] =
                "must be an integer between ${GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES} " +
                "and ${GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES}"
        }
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
        val concurrentMaxRaw =
            get("GUARDRAIL_CONCURRENT_STREAMS_MAX", "miru.guardrails.concurrentStreams.max", null)
                ?: GuardrailsConfig.DEFAULT_CONCURRENT_STREAMS_MAX.toString()
        val concurrentMax = concurrentMaxRaw.toIntOrNull()
        if (
            concurrentMax == null ||
            concurrentMax !in GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX..GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX
        ) {
            errors["GUARDRAIL_CONCURRENT_STREAMS_MAX"] =
                "must be an integer between ${GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX} " +
                "and ${GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX}"
        }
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
            pausedTimeoutMinutes = pausedMinutes ?: GuardrailsConfig.DEFAULT_PAUSED_TIMEOUT_MINUTES,
            pausedTimeoutMessage = pausedTimeoutMessage,
            concurrentStreamsMode = concurrentMode,
            concurrentStreamsMax = concurrentMax ?: GuardrailsConfig.DEFAULT_CONCURRENT_STREAMS_MAX,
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
        if (raw.length > GuardrailsConfig.MAX_MESSAGE_LENGTH || raw.any { it.code < 0x20 || it.code == 0x7F }) {
            errors[envKey] = "must be at most ${GuardrailsConfig.MAX_MESSAGE_LENGTH} characters without control characters"
            return default
        }
        return raw
    }

    private fun parseCorsAllowedOrigins(
        originsRaw: String,
        errors: MutableMap<String, String>,
    ): List<String> {
        if (originsRaw.isBlank()) return emptyList()
        val rawEntries = originsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (rawEntries.isEmpty()) {
            errors["MIRU_CORS_ALLOWED_ORIGINS"] =
                "must contain one or more explicit http:// or https:// origins without wildcards, paths, queries, or userinfo"
            return emptyList()
        }
        val normalized = mutableListOf<String>()
        val invalid = mutableListOf<String>()
        for (entry in rawEntries) {
            val parsed = CorsOrigin.parse(entry)
            if (parsed == null) {
                invalid += entry
            } else {
                normalized += parsed.normalized
            }
        }
        if (invalid.isNotEmpty()) {
            errors["MIRU_CORS_ALLOWED_ORIGINS"] =
                "contains invalid origin(s): ${invalid.joinToString(", ")} — each entry must be an explicit " +
                "http:// or https:// origin with a valid host (optional port) and no wildcards, userinfo, path, query, or fragment"
            return emptyList()
        }
        return normalized.distinct()
    }

    private fun isValidHttpUrl(raw: String): Boolean =
        runCatching {
            val uri = URI(raw)
            (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)

    private fun containsControlChars(raw: String): Boolean = raw.any { it.code < 0x20 || it.code == 0x7F }

    private fun decodeQueryKey(rawKey: String): String =
        Either
            .catch { URLDecoder.decode(rawKey, StandardCharsets.UTF_8) }
            .fold(ifLeft = { rawKey }, ifRight = { it })
            .trim()
            .lowercase()

    @Suppress("ReturnCount")
    private fun validateSqlitePath(path: String): String? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) {
            return "must not be blank when DB_ENGINE=sqlite"
        }
        if (containsControlChars(path)) {
            return "must not contain control characters"
        }
        val lower = trimmed.lowercase()
        if (lower.startsWith(":resource:")) {
            return "must not use sqlite-jdbc :resource: specifiers"
        }
        if (lower == ":memory:") {
            return null
        }
        if (lower.startsWith("file:")) {
            val queryIdx = trimmed.indexOf('?')
            if (queryIdx >= 0) {
                val query = trimmed.substring(queryIdx + 1).substringBefore('#')
                val unsupported =
                    query
                        .split('&')
                        .filter { it.isNotEmpty() }
                        .map { decodeQueryKey(it.substringBefore('=')) }
                        .firstOrNull { it.isEmpty() || it !in ALLOWED_SQLITE_URI_PARAMS }
                if (unsupported != null) {
                    return "contains unsupported SQLite URI query parameter '$unsupported'"
                }
            }
            return null
        }
        return if ('?' in trimmed || ';' in trimmed) {
            "must not contain '?' or ';' in a filesystem path"
        } else {
            null
        }
    }

    @Suppress("ReturnCount")
    private fun validatePostgresJdbcUrl(
        url: String,
        isReadUrl: Boolean,
    ): String? {
        if (url.isBlank() || !url.startsWith("jdbc:postgresql://")) {
            return if (isReadUrl) {
                "must be a valid jdbc:postgresql:// URL when set"
            } else {
                "must be a valid jdbc:postgresql:// URL when DB_ENGINE=postgres"
            }
        }
        if (containsControlChars(url)) {
            return "must not contain control characters"
        }
        val queryIdx = url.indexOf('?')
        if (queryIdx >= 0) {
            val query = url.substring(queryIdx + 1).substringBefore('#')
            val disallowed =
                query
                    .split('&')
                    .filter { it.isNotEmpty() }
                    .map { decodeQueryKey(it.substringBefore('=')) }
                    .firstOrNull { it in DISALLOWED_POSTGRES_JDBC_PARAMS }
            if (disallowed != null) {
                return "contains disallowed PostgreSQL JDBC parameter '$disallowed'"
            }
        }
        return null
    }

    private val ALLOWED_SQLITE_URI_PARAMS = setOf("mode", "cache", "immutable")
    private val DISALLOWED_POSTGRES_JDBC_PARAMS =
        setOf(
            "socketfactory",
            "socketfactoryarg",
            "sslfactory",
            "sslfactoryarg",
            "sslpasswordcallback",
            "authenticationpluginclassname",
            "loggerfile",
            "options",
        )
}

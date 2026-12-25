package app.hononeko.miru.config

import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.persistence.model.GuardrailMode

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
    val imageLibPath: String? = null,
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

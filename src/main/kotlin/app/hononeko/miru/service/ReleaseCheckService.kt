package app.hononeko.miru.service

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ReleaseCheckStateRecord
import app.hononeko.miru.persistence.repository.ReleaseCheckStateRepository
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val logger = LoggerFactory.getLogger("app.hononeko.miru.service.ReleaseCheckService")

private const val CONNECT_TIMEOUT_MS = 3_000L
private const val REQUEST_TIMEOUT_MS = 5_000L
private const val SOCKET_TIMEOUT_MS = 5_000L
private const val SEMVER_CORE_PARTS = 3

fun createReleaseCheckHttpClient(
    engine: HttpClientEngine = Java.create(),
): HttpClient =
    HttpClient(engine) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
            socketTimeoutMillis = SOCKET_TIMEOUT_MS
        }
    }

internal data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String>? = null,
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        val coreCmp = compareValuesBy(this, other, SemVer::major, SemVer::minor, SemVer::patch)
        if (coreCmp != 0) return coreCmp

        val left = prerelease
        val right = other.prerelease
        return when {
            left == null && right == null -> 0
            left == null -> 1
            right == null -> -1
            else -> comparePrerelease(left, right)
        }
    }

    fun normalizedCore(): String =
        if (prerelease == null) {
            "$major.$minor.$patch"
        } else {
            "$major.$minor.$patch-${prerelease.joinToString(".")}"
        }

    companion object {
        fun parse(raw: String): SemVer? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            val withoutPrefix =
                if (trimmed.startsWith('v', ignoreCase = true)) {
                    trimmed.substring(1)
                } else {
                    trimmed
                }
            val withoutBuild = withoutPrefix.substringBefore('+')
            val hyphenIdx = withoutBuild.indexOf('-')
            val core = if (hyphenIdx >= 0) withoutBuild.substring(0, hyphenIdx) else withoutBuild
            val prereleaseRaw = if (hyphenIdx >= 0) withoutBuild.substring(hyphenIdx + 1) else null

            val coreParts = core.split('.')
            if (coreParts.size != SEMVER_CORE_PARTS) return null
            if (coreParts.any { part -> part.isEmpty() || !part.all(Char::isDigit) }) return null

            val major = coreParts[0].toIntOrNull() ?: return null
            val minor = coreParts[1].toIntOrNull() ?: return null
            val patch = coreParts[2].toIntOrNull() ?: return null

            val prerelease =
                if (prereleaseRaw != null) {
                    if (prereleaseRaw.isEmpty()) return null
                    val parts = prereleaseRaw.split('.')
                    if (parts.any { part -> part.isEmpty() || !part.all { ch -> ch.isLetterOrDigit() || ch == '-' } }) {
                        return null
                    }
                    parts
                } else {
                    null
                }

            return SemVer(major = major, minor = minor, patch = patch, prerelease = prerelease)
        }

        private fun comparePrerelease(
            left: List<String>,
            right: List<String>,
        ): Int {
            val limit = min(left.size, right.size)
            for (i in 0 until limit) {
                val a = left[i]
                val b = right[i]
                val aNum = a.all(Char::isDigit)
                val bNum = b.all(Char::isDigit)
                val cmp =
                    when {
                        aNum && bNum -> compareNumericStrings(a, b)
                        aNum -> -1
                        bNum -> 1
                        else -> a.compareTo(b)
                    }
                if (cmp != 0) return cmp
            }
            return left.size.compareTo(right.size)
        }

        private fun compareNumericStrings(
            left: String,
            right: String,
        ): Int {
            val a = left.trimStart('0')
            val b = right.trimStart('0')
            return if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)
        }
    }
}

@Serializable
private data class GitHubLatestReleaseDto(
    @SerialName("tag_name")
    val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url")
    val htmlUrl: String? = null,
    @SerialName("published_at")
    val publishedAt: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)

data class ReleaseInfo(
    val version: String,
    val tagName: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val publishedAtMs: Long? = null,
)

data class SystemUpdateStatus(
    val currentVersion: String,
    val updateAvailable: Boolean,
    val latestRelease: ReleaseInfo? = null,
    val checkedAtMs: Long? = null,
)

class ReleaseCheckService(
    private val currentVersion: String,
    private val enabled: Boolean,
    private val httpClientProvider: () -> HttpClient,
    private val stateRepository: ReleaseCheckStateRepository? = null,
    private val releaseApiUrl: String = DEFAULT_RELEASE_API_URL,
    private val cronCooldown: Duration = DEFAULT_CRON_COOLDOWN,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    val isEnabled: Boolean get() = enabled

    private val mutex = Mutex()

    @Volatile
    private var lastState: ReleaseCheckStateRecord? = null

    /**
     * Serves the latest leader-checked release status from persistence (or in-memory fallback)
     * without making outbound GitHub HTTP calls during admin page loads.
     */
    suspend fun getUpdateStatus(): Either<MiruError, SystemUpdateStatus> {
        if (!enabled) {
            return Either.Right(
                SystemUpdateStatus(
                    currentVersion = currentVersion,
                    updateAvailable = false,
                ),
            )
        }

        val state = readCurrentState()
        return Either.Right(
            if (state == null) {
                SystemUpdateStatus(
                    currentVersion = currentVersion,
                    updateAvailable = false,
                )
            } else {
                toStatus(state)
            },
        )
    }

    /**
     * Queries GitHub Releases for the latest stable release, persists the snapshot for leader/follower
     * consistency, and returns a human-readable summary for the scheduled job run log.
     *
     * When [force] is `false` (scheduled cron runs), enforces [cronCooldown] against overly aggressive
     * custom schedules; when [force] is `true` (manual Run Now or cold-start), bypasses the cooldown.
     */
    suspend fun refreshUpdateStatus(force: Boolean = false): Either<MiruError, String> {
        if (!enabled) {
            return Either.Right("Release update checks are disabled")
        }

        return mutex.withLock {
            val nowMs = clockMs()
            val existing = readCurrentState()
            if (!force && existing != null) {
                val elapsedMs = nowMs - existing.checkedAtMs
                if (elapsedMs in 0 until cronCooldown.inWholeMilliseconds) {
                    return@withLock Either.Right("Skipped (checked recently; ${formatSummary(existing)})")
                }
            }

            when (val fetched = fetchLatestRelease()) {
                is Either.Left -> Either.Left(fetched.value)
                is Either.Right -> {
                    val (latestSemVer, dto) = fetched.value
                    val storeNowMs = clockMs()
                    val trimmedTag = dto.tagName.trim()
                    val record =
                        ReleaseCheckStateRecord(
                            latestVersion = latestSemVer.normalizedCore(),
                            latestTagName = trimmedTag,
                            latestName = dto.name?.trim()?.takeIf { it.isNotEmpty() } ?: trimmedTag,
                            latestBody = dto.body.orEmpty().take(MAX_RELEASE_NOTES_CHARS),
                            latestHtmlUrl = sanitizeHtmlUrl(dto.htmlUrl),
                            latestPublishedAtMs = parsePublishedAtMs(dto.publishedAt),
                            checkedAtMs = storeNowMs,
                            updatedAtMs = storeNowMs,
                        )
                    lastState = record
                    stateRepository?.upsert(record)?.onLeft { error ->
                        logger.warn("Failed to persist release check state: {}", error.message)
                    }
                    Either.Right(formatSummary(record))
                }
            }
        }
    }

    private suspend fun readCurrentState(): ReleaseCheckStateRecord? =
        stateRepository?.get()?.fold(
            ifLeft = { error ->
                logger.warn("Failed to read persisted release check state: {}", error.message)
                lastState
            },
            ifRight = { persisted ->
                if (persisted != null) {
                    lastState = persisted
                    persisted
                } else {
                    lastState
                }
            },
        ) ?: lastState

    private fun toStatus(state: ReleaseCheckStateRecord): SystemUpdateStatus {
        val latestSemVer = SemVer.parse(state.latestVersion)
        val currentSemVer = SemVer.parse(currentVersion)
        val updateAvailable = latestSemVer != null && currentSemVer != null && latestSemVer > currentSemVer
        val latestRelease =
            if (updateAvailable) {
                ReleaseInfo(
                    version = state.latestVersion,
                    tagName = state.latestTagName,
                    name = state.latestName,
                    body = state.latestBody,
                    htmlUrl = state.latestHtmlUrl,
                    publishedAtMs = state.latestPublishedAtMs,
                )
            } else {
                null
            }
        return SystemUpdateStatus(
            currentVersion = currentVersion,
            updateAvailable = updateAvailable,
            latestRelease = latestRelease,
            checkedAtMs = state.checkedAtMs,
        )
    }

    private fun formatSummary(state: ReleaseCheckStateRecord): String {
        val latestSemVer = SemVer.parse(state.latestVersion)
        val currentSemVer = SemVer.parse(currentVersion)
        return when {
            latestSemVer != null && currentSemVer != null && latestSemVer > currentSemVer ->
                "Update available: ${state.latestVersion}"
            currentSemVer != null ->
                "Up to date (${currentSemVer.normalizedCore()})"
            else ->
                "Up to date ($currentVersion; latest ${state.latestVersion})"
        }
    }

    private suspend fun fetchLatestRelease(): Either<MiruError.UpstreamUnavailable, Pair<SemVer, GitHubLatestReleaseDto>> =
        try {
            val response =
                httpClientProvider().get(releaseApiUrl) {
                    header(HttpHeaders.Accept, GITHUB_ACCEPT_HEADER)
                    header(GITHUB_API_VERSION_HEADER, GITHUB_API_VERSION)
                    header(HttpHeaders.UserAgent, "Miru/$currentVersion")
                }
            if (!response.status.isSuccess()) {
                val message = "GitHub release check returned HTTP ${response.status.value}"
                logger.debug(message)
                Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
            } else {
                val dto = MiruJson.decodeFromString<GitHubLatestReleaseDto>(response.bodyAsText())
                if (dto.draft || dto.prerelease) {
                    val message = "Latest GitHub release '${dto.tagName}' is a draft or prerelease"
                    logger.debug(message)
                    Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
                } else {
                    val parsed = SemVer.parse(dto.tagName)
                    if (parsed == null) {
                        val message = "Latest GitHub release '${dto.tagName}' is not a valid SemVer tag"
                        logger.debug(message)
                        Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
                    } else {
                        Either.Right(parsed to dto)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = "GitHub release check failed: ${e.message ?: e::class.simpleName}"
            logger.debug(message)
            Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
        }

    private fun sanitizeHtmlUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed.startsWith(ALLOWED_HTML_URL_PREFIX)) trimmed else DEFAULT_RELEASES_HTML_URL
    }

    private fun parsePublishedAtMs(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
    }

    companion object {
        const val DEFAULT_RELEASE_API_URL = "https://api.github.com/repos/hononeko/miru/releases/latest"
        const val DEFAULT_RELEASES_HTML_URL = "https://github.com/hononeko/miru/releases"
        const val ALLOWED_HTML_URL_PREFIX = "https://github.com/hononeko/miru/"
        const val MAX_RELEASE_NOTES_CHARS = 65_536
        private const val GITHUB_ACCEPT_HEADER = "application/vnd.github+json"
        private const val GITHUB_API_VERSION_HEADER = "X-GitHub-Api-Version"
        private const val GITHUB_API_VERSION = "2022-11-28"
        val DEFAULT_CRON_COOLDOWN: Duration = 5.minutes
    }
}

package app.hononeko.miru.service

import app.hononeko.miru.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ReleaseInfoDto
import app.hononeko.miru.http.SystemUpdateStatusResponse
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
import kotlin.time.Duration.Companion.hours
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

class ReleaseCheckService(
    private val currentVersion: String,
    private val enabled: Boolean,
    private val httpClientProvider: () -> HttpClient,
    private val releaseApiUrl: String = DEFAULT_RELEASE_API_URL,
    private val successCacheTtl: Duration = DEFAULT_SUCCESS_CACHE_TTL,
    private val failureCacheTtl: Duration = DEFAULT_FAILURE_CACHE_TTL,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class CachedResult(
        val response: SystemUpdateStatusResponse,
        val expiresAtMs: Long,
    )

    private val mutex = Mutex()
    private var cached: CachedResult? = null

    suspend fun checkForUpdate(): Either<MiruError, SystemUpdateStatusResponse> {
        if (!enabled) {
            return Either.Right(
                SystemUpdateStatusResponse(
                    currentVersion = currentVersion,
                    updateAvailable = false,
                ),
            )
        }

        return mutex.withLock {
            val nowMs = clockMs()
            val currentCache = cached
            if (currentCache != null && nowMs < currentCache.expiresAtMs) {
                return@withLock Either.Right(currentCache.response)
            }

            val fetched = fetchLatestRelease()
            val storeNowMs = clockMs()
            if (fetched == null) {
                val fallback =
                    SystemUpdateStatusResponse(
                        currentVersion = currentVersion,
                        updateAvailable = false,
                        latestRelease = null,
                        checkedAtMs = storeNowMs,
                    )
                cached = CachedResult(fallback, storeNowMs + failureCacheTtl.inWholeMilliseconds)
                return@withLock Either.Right(fallback)
            }

            val (latestSemVer, dto) = fetched
            val currentSemVer = SemVer.parse(currentVersion)
            val updateAvailable = currentSemVer != null && latestSemVer > currentSemVer
            val latestRelease =
                if (updateAvailable) {
                    val trimmedTag = dto.tagName.trim()
                    ReleaseInfoDto(
                        version = latestSemVer.normalizedCore(),
                        tagName = trimmedTag,
                        name = dto.name?.trim()?.takeIf { it.isNotEmpty() } ?: trimmedTag,
                        body = dto.body.orEmpty().take(MAX_RELEASE_NOTES_CHARS),
                        htmlUrl = sanitizeHtmlUrl(dto.htmlUrl),
                        publishedAtMs = parsePublishedAtMs(dto.publishedAt),
                    )
                } else {
                    null
                }

            val response =
                SystemUpdateStatusResponse(
                    currentVersion = currentVersion,
                    updateAvailable = updateAvailable,
                    latestRelease = latestRelease,
                    checkedAtMs = storeNowMs,
                )
            cached = CachedResult(response, storeNowMs + successCacheTtl.inWholeMilliseconds)
            Either.Right(response)
        }
    }

    private suspend fun fetchLatestRelease(): Pair<SemVer, GitHubLatestReleaseDto>? =
        try {
            val response =
                httpClientProvider().get(releaseApiUrl) {
                    header(HttpHeaders.Accept, GITHUB_ACCEPT_HEADER)
                    header(GITHUB_API_VERSION_HEADER, GITHUB_API_VERSION)
                    header(HttpHeaders.UserAgent, "Miru/$currentVersion")
                }
            if (!response.status.isSuccess()) {
                logger.debug("GitHub release check returned HTTP {}", response.status.value)
                null
            } else {
                val dto = MiruJson.decodeFromString<GitHubLatestReleaseDto>(response.bodyAsText())
                if (dto.draft || dto.prerelease) {
                    logger.debug("Ignoring draft or prerelease GitHub release '{}'", dto.tagName)
                    null
                } else {
                    val parsed = SemVer.parse(dto.tagName)
                    if (parsed == null) {
                        logger.debug("Ignoring GitHub release with non-SemVer tag '{}'", dto.tagName)
                        null
                    } else {
                        parsed to dto
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("GitHub release check failed: {}", e.message ?: e::class.simpleName)
            null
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
        val DEFAULT_SUCCESS_CACHE_TTL: Duration = 6.hours
        val DEFAULT_FAILURE_CACHE_TTL: Duration = 15.minutes
    }
}

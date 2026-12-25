package app.hononeko.miru.adapter.http

import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val DEFAULT_JWT_EXPIRY_LEEWAY_MS = 30_000L
private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+\S+""")
private val API_KEY_HEADER_REGEX = Regex("""(?i)\bX-API-Key\s*:\s*\S+""")
private val JSON_SECRET_FIELD_REGEX =
    Regex("""(?i)("(?:access|refresh|token|subsonicToken|subsonicSalt|password|api_key|apiKey)"\s*:\s*")[^"]*(")""")

/** Immutable JWT lease returned to callers for a single outbound authenticated request. */
data class JwtLease<out M>(
    val accessToken: String,
    val refreshToken: String? = null,
    val generation: Long,
    val metadata: M,
    val expiresAtMs: Long? = null,
) {
    override fun toString(): String =
        "JwtLease(accessToken=***, refreshToken=${if (refreshToken != null) "***" else "null"}, " +
            "generation=$generation, expiresAtMs=$expiresAtMs)"
}

/** Fresh JWT credentials produced by an upstream login or refresh endpoint. */
data class JwtCredentials<out M>(
    val accessToken: String,
    val refreshToken: String? = null,
    val metadata: M,
    val expiresAtMs: Long? = null,
) {
    override fun toString(): String =
        "JwtCredentials(accessToken=***, refreshToken=${if (refreshToken != null) "***" else "null"}, " +
            "expiresAtMs=$expiresAtMs)"
}

/** Outcome of a streaming request attempt executed under [JwtAuthSession.executeStreamingWithRetry]. */
sealed interface StreamingJwtAttempt<out T> {
    data class Completed<T>(
        val result: Either<MiruError, T>,
        val unauthorized: Boolean = false,
    ) : StreamingJwtAttempt<T>

    data object Unauthorized : StreamingJwtAttempt<Nothing>
}

/**
 * Shared thread-safe JWT session state machine used by media server adapters (Navidrome and
 * Dispatcharr).
 *
 * Guarantees:
 * - Lazy double-checked login serialized under a [Mutex] with monotonic generation tracking so
 *   concurrent `401` callers coalesce onto a single refresh/re-login instead of thundering-herding.
 * - Optional proactive expiry checks via [clock] and [expiryLeewayMs].
 * - Out-of-order-safe token rotation ([rotateAccessToken]) guarded by `(usedAccessToken, usedGeneration)`.
 * - Single-retry `401` execution helpers for both buffered and streaming HTTP calls.
 */
class JwtAuthSession<M>(
    private val authenticate: suspend () -> Either<MiruError, JwtCredentials<M>>,
    private val refresh: (suspend (JwtLease<M>) -> JwtCredentials<M>?)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val expiryLeewayMs: Long = DEFAULT_JWT_EXPIRY_LEEWAY_MS,
) {
    private val mutex = Mutex()
    private var nextGeneration: Long = 0L

    @Volatile
    private var state: JwtLease<M>? = null

    /** Lock-free read of the current session metadata, if authenticated. */
    fun peekMetadata(): M? = state?.metadata

    /** Returns any currently cached access/refresh tokens for error/log redaction. */
    fun currentTokensForRedaction(): List<String> {
        val current = state ?: return emptyList()
        return buildList {
            if (current.accessToken.isNotEmpty()) add(current.accessToken)
            current.refreshToken?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    /** Returns a valid [JwtLease], lazily authenticating or refreshing if missing or near expiry. */
    suspend fun currentLease(): Either<MiruError, JwtLease<M>> {
        val existing = state
        if (existing != null && !isExpiredOrExpiring(existing)) {
            return existing.right()
        }
        return mutex.withLock {
            val current = state
            if (current != null && !isExpiredOrExpiring(current)) {
                return@withLock current.right()
            }
            if (current != null && refresh != null) {
                val refreshed = refresh.invoke(current)
                if (refreshed != null && refreshed.accessToken.isNotBlank()) {
                    return@withLock storeCredentialsLocked(refreshed, fallbackRefreshToken = current.refreshToken).right()
                }
            }
            authenticateLocked()
        }
    }

    /**
     * Handles an upstream `401 Unauthorized` response by coalescing onto any newer generation
     * already obtained concurrently, attempting [refresh] when available, and falling back to
     * full [authenticate].
     */
    suspend fun refreshAfterUnauthorized(failedLease: JwtLease<M>): Either<MiruError, JwtLease<M>> =
        mutex.withLock {
            val current = state
            if (current != null && current.generation > failedLease.generation && !isExpiredOrExpiring(current)) {
                return@withLock current.right()
            }
            if (refresh != null) {
                val candidate = current ?: failedLease
                val refreshed = refresh.invoke(candidate)
                if (refreshed != null && refreshed.accessToken.isNotBlank()) {
                    return@withLock storeCredentialsLocked(
                        refreshed,
                        fallbackRefreshToken = current?.refreshToken ?: failedLease.refreshToken,
                    ).right()
                }
            }
            authenticateLocked()
        }

    /**
     * Records a rotated access token returned on an upstream response header (e.g. Navidrome's
     * `X-ND-Authorization`) only when the active lease still matches [usedAccessToken] and
     * [usedGeneration], preventing out-of-order responses from clobbering newer logins.
     */
    suspend fun rotateAccessToken(
        usedAccessToken: String,
        newAccessToken: String,
        usedGeneration: Long? = null,
    ) {
        val trimmed = newAccessToken.trim()
        if (trimmed.isEmpty() || trimmed == usedAccessToken) return
        mutex.withLock {
            val current = state ?: return@withLock
            if (current.accessToken == usedAccessToken && (usedGeneration == null || current.generation == usedGeneration)) {
                nextGeneration = maxOf(nextGeneration + 1L, current.generation + 1L)
                state = current.copy(accessToken = trimmed, generation = nextGeneration)
            }
        }
    }

    /** Clears the cached session if [failedAccessToken] is `null` or still matches the active token. */
    suspend fun invalidate(failedAccessToken: String? = null) {
        mutex.withLock {
            val current = state ?: return@withLock
            if (failedAccessToken == null || current.accessToken == failedAccessToken) {
                state = null
            }
        }
    }

    /**
     * Executes [send] with an active JWT lease, retrying once after [refreshAfterUnauthorized] on
     * `401 Unauthorized` and invalidating the token if the retry is also unauthorized.
     */
    suspend fun executeWithRetry(
        isUnauthorized: (HttpResponse) -> Boolean = { it.status == HttpStatusCode.Unauthorized },
        send: suspend (JwtLease<M>) -> Either<MiruError, HttpResponse>,
    ): Either<MiruError, Pair<HttpResponse, JwtLease<M>>> {
        val initialLease =
            currentLease().fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val firstResponse =
            send(initialLease).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        if (!isUnauthorized(firstResponse)) {
            return (firstResponse to initialLease).right()
        }

        val refreshedLease =
            refreshAfterUnauthorized(initialLease).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val retryResponse =
            send(refreshedLease).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        if (isUnauthorized(retryResponse)) {
            invalidate(refreshedLease.accessToken)
        }
        return (retryResponse to refreshedLease).right()
    }

    /**
     * Executes a streaming HTTP call with single-retry `401` refresh/re-login semantics without
     * buffering the response outside the streaming `execute {}` block.
     */
    suspend fun <T> executeStreamingWithRetry(
        attempt: suspend (lease: JwtLease<M>, allowUnauthorizedRetry: Boolean) -> Either<MiruError, StreamingJwtAttempt<T>>,
    ): Either<MiruError, T> {
        val initialLease =
            currentLease().fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val firstOutcome =
            attempt(initialLease, true).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        when (firstOutcome) {
            is StreamingJwtAttempt.Completed -> {
                if (firstOutcome.unauthorized) {
                    invalidate(initialLease.accessToken)
                }
                return firstOutcome.result
            }

            StreamingJwtAttempt.Unauthorized -> Unit
        }

        val refreshedLease =
            refreshAfterUnauthorized(initialLease).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val retryOutcome =
            attempt(refreshedLease, false).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        return when (retryOutcome) {
            is StreamingJwtAttempt.Completed -> {
                if (retryOutcome.unauthorized) {
                    invalidate(refreshedLease.accessToken)
                }
                retryOutcome.result
            }

            StreamingJwtAttempt.Unauthorized -> {
                invalidate(refreshedLease.accessToken)
                MiruError
                    .UpstreamAuthError(
                        provider = "media_server",
                        message = "Upstream rejected refreshed JWT credentials (HTTP 401)",
                    ).left()
            }
        }
    }

    private suspend fun authenticateLocked(): Either<MiruError, JwtLease<M>> =
        authenticate().fold(
            ifLeft = { err ->
                if (err is MiruError.UpstreamAuthError) {
                    state = null
                }
                err.left()
            },
            ifRight = { creds ->
                storeCredentialsLocked(creds, fallbackRefreshToken = null).right()
            },
        )

    private fun storeCredentialsLocked(
        creds: JwtCredentials<M>,
        fallbackRefreshToken: String?,
    ): JwtLease<M> {
        nextGeneration += 1L
        val lease =
            JwtLease(
                accessToken = creds.accessToken,
                refreshToken = creds.refreshToken?.takeIf { it.isNotBlank() } ?: fallbackRefreshToken,
                generation = nextGeneration,
                metadata = creds.metadata,
                expiresAtMs = creds.expiresAtMs,
            )
        state = lease
        return lease
    }

    private fun isExpiredOrExpiring(lease: JwtLease<M>): Boolean {
        val expiresAt = lease.expiresAtMs ?: return false
        return clock() + expiryLeewayMs >= expiresAt
    }

    companion object {
        const val DEFAULT_EXPIRY_LEEWAY_MS: Long = DEFAULT_JWT_EXPIRY_LEEWAY_MS

        /** Redacts Bearer tokens, API keys, JSON credential fields, and explicit secret literals. */
        fun redactSecrets(
            text: String,
            extraSecrets: List<String> = emptyList(),
        ): String {
            val redactedBearer = BEARER_TOKEN_REGEX.replace(text, "Bearer [REDACTED]")
            val redactedKey = API_KEY_HEADER_REGEX.replace(redactedBearer, "X-API-Key: [REDACTED]")
            val redactedJson = JSON_SECRET_FIELD_REGEX.replace(redactedKey, "$1[REDACTED]$2")
            return UrlRedactor.sanitizeErrorText(redactedJson, extraSecrets)
        }
    }
}

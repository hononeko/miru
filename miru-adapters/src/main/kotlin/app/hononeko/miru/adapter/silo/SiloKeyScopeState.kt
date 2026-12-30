package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.readBoundedBodyPrefixText
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode

internal const val DEFAULT_SCOPE_PROBE_TTL_MS = 10L * 60L * 1_000L
private const val HTTP_SUCCESS_MIN = 200
private const val HTTP_SUCCESS_MAX = 299
private const val MAX_PROBE_DRAIN_BYTES = 64 * 1024

/**
 * Silo API endpoints whose availability depends on whether the configured API key is an unscoped
 * administrator key or a least-privilege `admin:monitor:read` key (or server version support).
 */
internal enum class SiloScopeCapability {
    LIBRARIES_READ,
    REQUESTS_WRITE,
    ISSUES_QUEUE_READ,
}

/**
 * Shared, bounded-TTL cache of Silo API key scope probe outcomes owned by [SiloMediaServerAdapter]
 * and shared with [SiloMediaRequestsAdapter] and [SiloMediaIssuesAdapter].
 *
 * Uses generation-guarded writes so in-flight probes cannot repopulate cleared state after
 * [clear], and expires entries after [ttlMs] so in-place key upgrades take effect without restart.
 */
internal class SiloKeyScopeState(
    ttlMs: Long = DEFAULT_SCOPE_PROBE_TTL_MS,
    clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val cache =
        BoundedTtlCache<SiloScopeCapability, Boolean>(
            maxEntries = SiloScopeCapability.entries.size,
            defaultTtlMs = ttlMs,
            clock = clockMs,
        )

    fun currentGeneration(): Long = synchronized(lock) { cache.currentGeneration() }

    fun get(capability: SiloScopeCapability): Boolean? = cache.get(capability)

    fun isDenied(capability: SiloScopeCapability): Boolean = cache.get(capability) == false

    fun recordIfGeneration(
        expectedGeneration: Long,
        capability: SiloScopeCapability,
        allowed: Boolean,
    ): Boolean =
        synchronized(lock) {
            cache.putIfGeneration(expectedGeneration, capability, allowed)
        }

    fun markDenied(capability: SiloScopeCapability) {
        synchronized(lock) {
            // Bump generation so in-flight probes started before this live 403 cannot overwrite it back to true.
            cache.invalidateKey(capability)
            cache.put(capability, false)
        }
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
        }
    }
}

/**
 * Returns `true` when [this] represents an upstream HTTP `403 Forbidden` / insufficient-scope
 * rejection, checking structured fields only (never prose error messages).
 */
internal fun MiruError.isSiloForbiddenScopeError(): Boolean =
    this is MiruError.UpstreamAuthError &&
        (httpStatusCode == HttpStatusCode.Forbidden.value || reason == UpstreamAuthReason.INSUFFICIENT_SCOPE)

/**
 * Probes a Silo endpoint via streaming GET, draining up to [MAX_PROBE_DRAIN_BYTES] on every status
 * path so OkHttp connection pooling always reuses keep-alive sockets without buffering oversized
 * response payloads.
 */
internal suspend fun probeSiloAccess(
    sharedHttp: MediaServerHttpClient,
    url: String,
    operation: String,
    notFoundResource: String,
    deniedStatuses: Set<HttpStatusCode>,
    configure: HttpRequestBuilder.() -> Unit = {},
): Either<MiruError, Boolean> =
    either {
        val status =
            sharedHttp
                .executeStreamingRaw(
                    url = url,
                    method = HttpMethod.Get,
                    operation = operation,
                    notFoundResource = notFoundResource,
                    onResponse = { response ->
                        // Consume normal responses to EOF (bounded) so HTTP/1.1 connections return to the pool.
                        readBoundedBodyPrefixText(response, MAX_PROBE_DRAIN_BYTES)
                        Either.Right(response.status)
                    },
                    configure = configure,
                ).bind()
        when {
            status.value in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX -> true
            status in deniedStatuses -> false
            else ->
                raise(
                    sharedHttp.mapStatusError(
                        status = status,
                        operation = operation,
                        notFoundResource = notFoundResource,
                    ),
                )
        }
    }

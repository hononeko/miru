package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.readBoundedBodyPrefixText
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.util.concurrent.atomic.AtomicReference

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
    ISSUES_WRITE,
}

/**
 * Lock-free, bounded-TTL cache of Silo API key scope probe outcomes owned by [SiloMediaServerAdapter]
 * and shared with [SiloMediaRequestsAdapter] and [SiloMediaIssuesAdapter].
 *
 * Uses immutable [ScopeState] snapshots in an [AtomicReference] with generation-guarded CAS writes
 * so in-flight probes cannot overwrite live `403` denials ([markDenied]) or repopulate cleared state
 * after [clear]. Entries expire after [ttlMs] so in-place key upgrades take effect without restart.
 */
internal class SiloKeyScopeState(
    private val ttlMs: Long = DEFAULT_SCOPE_PROBE_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class ScopeEntry(
        val allowed: Boolean,
        val expiresAtMs: Long,
    ) {
        fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs
    }

    private data class ScopeState(
        val entries: Map<SiloScopeCapability, ScopeEntry> = emptyMap(),
        val generation: Long = 0L,
    )

    private val stateRef = AtomicReference(ScopeState())

    fun currentGeneration(): Long = stateRef.get().generation

    fun get(capability: SiloScopeCapability): Boolean? {
        val entry = stateRef.get().entries[capability] ?: return null
        return if (entry.isExpired(clockMs())) null else entry.allowed
    }

    fun isDenied(capability: SiloScopeCapability): Boolean = get(capability) == false

    fun recordIfGeneration(
        expectedGeneration: Long,
        capability: SiloScopeCapability,
        allowed: Boolean,
    ): Boolean {
        val expiresAtMs = clockMs() + ttlMs
        while (true) {
            val current = stateRef.get()
            if (current.generation != expectedGeneration) return false
            val next =
                current.copy(
                    entries = current.entries + (capability to ScopeEntry(allowed = allowed, expiresAtMs = expiresAtMs)),
                )
            if (stateRef.compareAndSet(current, next)) return true
        }
    }

    fun markDenied(capability: SiloScopeCapability) {
        val expiresAtMs = clockMs() + ttlMs
        // Atomically record denial and bump generation so in-flight probes started before this live
        // 403 cannot overwrite it back to true.
        stateRef.updateAndGet { current ->
            ScopeState(
                entries = current.entries + (capability to ScopeEntry(allowed = false, expiresAtMs = expiresAtMs)),
                generation = current.generation + 1L,
            )
        }
    }

    fun markAllowed(capability: SiloScopeCapability) {
        val expiresAtMs = clockMs() + ttlMs
        stateRef.updateAndGet { current ->
            ScopeState(
                entries = current.entries + (capability to ScopeEntry(allowed = true, expiresAtMs = expiresAtMs)),
                generation = current.generation + 1L,
            )
        }
    }

    fun clear() {
        stateRef.updateAndGet { current ->
            ScopeState(entries = emptyMap(), generation = current.generation + 1L)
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

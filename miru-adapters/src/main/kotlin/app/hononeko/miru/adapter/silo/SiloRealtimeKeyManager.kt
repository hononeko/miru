package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.requireAllowedHttpOrigin
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.domain.MiruJson
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private const val ADMIN_API_KEYS_PATH = "/api/v2/admin/api-keys"
private const val SCOPE_ADMIN_MONITOR_READ = "admin:monitor:read"
private const val COMPANION_KEY_LABEL_PREFIX = "Miru Realtime"
private const val COMPANION_LABEL_HASH_CHARS = 8
private const val API_KEYS_PAGE_LIMIT = 200
private const val MAX_API_KEYS_PRUNE_PAGES = 10
private const val MAX_PRUNE_DELETE_COUNT = 500
private const val REVOKE_TIMEOUT_MS = 2_000L
private const val MAX_RETRY_AFTER_SECONDS = 300L

@Serializable
internal data class SiloAdminApiKeyCreateRequestDto(
    val label: String,
    val scopes: List<String>,
)

@Serializable
internal data class SiloAdminApiKeyCreatedDto(
    val id: String? = null,
    val key: String? = null,
    val label: String? = null,
    val scopes: List<String>? = null,
) {
    override fun toString(): String = "SiloAdminApiKeyCreatedDto(id=$id, key=***, label=$label, scopes=$scopes)"
}

@Serializable
internal data class SiloAdminApiKeyListItemDto(
    val id: String? = null,
    val label: String? = null,
    @SerialName("key_prefix") val keyPrefix: String? = null,
    val scopes: List<String>? = null,
)

@Serializable
internal data class SiloAdminApiKeyCollectionDto(
    val items: List<SiloAdminApiKeyListItemDto>? = null,
    val page: SiloPageInfoDto? = null,
)

/** Outcome of provisioning a temporary Silo `admin:monitor:read` realtime companion key. */
sealed interface SiloCompanionKeyResult {
    data class Provisioned(
        val key: String,
    ) : SiloCompanionKeyResult {
        override fun toString(): String = "Provisioned(key=***)"
    }

    data class NotPermitted(
        val statusCode: Int,
        val detail: String? = null,
    ) : SiloCompanionKeyResult

    data class TransientFailure(
        val reason: String,
        val retryAfterSeconds: Long? = null,
    ) : SiloCompanionKeyResult
}

/** Builds a deterministic per-instance Silo companion key label so restarts prune stale orphans cleanly. */
internal fun buildSiloRealtimeCompanionLabel(
    clientIdentifier: String?,
    baseUrl: String,
): String {
    val seed =
        clientIdentifier?.trim()?.takeIf { it.isNotEmpty() }
            ?: baseUrl.trim().trimEnd('/')
    val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(StandardCharsets.UTF_8))
    val shortHash =
        digest.joinToString("") { byte -> "%02x".format(byte) }.take(COMPANION_LABEL_HASH_CHARS)
    return "$COMPANION_KEY_LABEL_PREFIX ($shortHash)"
}

internal fun parseRetryAfterSeconds(headerValue: String?): Long? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val seconds = trimmed.toLongOrNull() ?: return null
    return seconds.coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
}

/**
 * Manages a stateless, runtime-scoped `admin:monitor:read` Silo companion API key used solely to
 * mint `/api/v2/events/ws-ticket` handshakes when the primary Silo API key is an unscoped
 * administrator key (workaround for Silo-Server/silo-server#7221).
 *
 * - Primary keys that already hold `admin:monitor:read` (or future Silo versions that admit
 *   unscoped admin keys on `ws-ticket`) never invoke this manager.
 * - Before minting, any stale `admin:monitor:read`-only keys with the same deterministic
 *   per-instance label are collected across pages and deleted so crashes do not accumulate orphans.
 * - On graceful stop, reload, or disconnect, the active companion key is revoked best-effort via
 *   `DELETE /api/v2/admin/api-keys/{id}` with `If-Match: *`.
 */
class SiloRealtimeKeyManager(
    private val httpClient: HttpClient,
    private val config: SiloConfig,
    private val allowedHttpOrigins: Set<ServerOrigin> = siloAllowedRestOrigins(config.baseUrl),
) {
    private data class ManagedCompanionKey(
        val id: String,
        val key: String,
    ) {
        override fun toString(): String = "ManagedCompanionKey(id=$id, key=***)"
    }

    private sealed interface PruneOutcome {
        data object Ok : PruneOutcome

        data class NotPermitted(
            val statusCode: Int,
            val detail: String? = null,
        ) : PruneOutcome

        data class TransientFailure(
            val reason: String,
            val retryAfterSeconds: Long? = null,
        ) : PruneOutcome
    }

    private val logger = LoggerFactory.getLogger(SiloRealtimeKeyManager::class.java)
    private val baseUrl = config.baseUrl.trimEnd('/')
    private val apiKeysUrl = "$baseUrl$ADMIN_API_KEYS_PATH"
    private val mutex = Mutex()

    internal val companionLabel: String = buildSiloRealtimeCompanionLabel(config.clientIdentifier, baseUrl)

    @Volatile
    private var activeCompanionKey: ManagedCompanionKey? = null

    @Volatile
    private var companionAuthenticated: Boolean = false

    @Volatile
    private var lastKnownSecretForRedaction: String? = null

    /** True once a managed companion key has successfully authenticated a WS ticket/session. */
    val isUsingManagedCompanionKey: Boolean
        get() = activeCompanionKey != null && companionAuthenticated

    /** True whenever a companion key is currently cached (even before its first ticket succeeds). */
    internal val hasCachedCompanionKey: Boolean
        get() = activeCompanionKey != null

    fun activeKeyOrNull(): String? = activeCompanionKey?.key

    fun currentSecretToRedact(): String? = activeCompanionKey?.key ?: lastKnownSecretForRedaction

    internal fun secretsToRedact(): List<String> =
        listOfNotNull(activeCompanionKey?.key, lastKnownSecretForRedaction)
            .filter { it.isNotEmpty() }
            .distinct()

    internal fun markCompanionAuthenticated(key: String) {
        if (activeCompanionKey?.key == key) {
            companionAuthenticated = true
        }
    }

    internal fun markPrimaryKeyAuthenticated() {
        companionAuthenticated = false
    }

    /**
     * Returns the active companion key or mints a fresh `admin:monitor:read` key using the primary
     * unscoped admin API key.
     *
     * When [replaceIfKey] is non-null, performs a CAS check: only revokes and re-mints if the
     * currently cached key still matches [replaceIfKey] (or no key is cached).
     */
    suspend fun ensureCompanionKey(replaceIfKey: String? = null): SiloCompanionKeyResult =
        mutex.withLock {
            val current = activeCompanionKey
            if (current != null && (replaceIfKey == null || current.key != replaceIfKey)) {
                return@withLock SiloCompanionKeyResult.Provisioned(current.key)
            }
            if (current != null && current.key == replaceIfKey) {
                activeCompanionKey = null
                companionAuthenticated = false
                deleteKeyBestEffort(current.id)
            }

            when (val prune = pruneStaleCompanionKeys()) {
                is PruneOutcome.NotPermitted ->
                    return@withLock SiloCompanionKeyResult.NotPermitted(prune.statusCode, prune.detail)
                is PruneOutcome.TransientFailure ->
                    return@withLock SiloCompanionKeyResult.TransientFailure(prune.reason, prune.retryAfterSeconds)
                PruneOutcome.Ok -> Unit
            }

            when (val minted = mintCompanionKey()) {
                is MintOutcome.Created -> {
                    activeCompanionKey = minted.managedKey
                    lastKnownSecretForRedaction = minted.managedKey.key
                    companionAuthenticated = false
                    logger.info(
                        "Provisioned temporary Silo realtime companion key (scope={}, keyId={}, label={})",
                        SCOPE_ADMIN_MONITOR_READ,
                        minted.managedKey.id,
                        companionLabel,
                    )
                    SiloCompanionKeyResult.Provisioned(minted.managedKey.key)
                }

                is MintOutcome.NotPermitted ->
                    SiloCompanionKeyResult.NotPermitted(minted.statusCode, minted.detail)

                is MintOutcome.TransientFailure ->
                    SiloCompanionKeyResult.TransientFailure(minted.reason, minted.retryAfterSeconds)
            }
        }

    /** Clears the in-memory companion key cache without contacting Silo (e.g., after WS close 4002). */
    suspend fun invalidateCachedKey() {
        companionAuthenticated = false
        mutex.withLock {
            activeCompanionKey?.let { lastKnownSecretForRedaction = it.key }
            activeCompanionKey = null
        }
    }

    /** Revokes and clears the cached companion key only if it still matches [failingKey]. */
    suspend fun revokeIfMatches(failingKey: String) {
        withContext(NonCancellable) {
            val toRevoke =
                withTimeoutOrNull(REVOKE_TIMEOUT_MS) {
                    mutex.withLock {
                        val current = activeCompanionKey
                        if (current != null && current.key == failingKey) {
                            lastKnownSecretForRedaction = current.key
                            activeCompanionKey = null
                            companionAuthenticated = false
                            current
                        } else {
                            null
                        }
                    }
                }
            if (toRevoke != null) {
                withTimeoutOrNull(REVOKE_TIMEOUT_MS) {
                    deleteKeyBestEffort(toRevoke.id)
                }
            }
        }
    }

    /** Best-effort revokes the active companion key on stop, reload, or disconnect. */
    suspend fun revokeActiveKey() {
        companionAuthenticated = false
        withContext(NonCancellable) {
            val lockedTarget =
                withTimeoutOrNull(REVOKE_TIMEOUT_MS) {
                    mutex.withLock {
                        activeCompanionKey.also {
                            if (it != null) {
                                lastKnownSecretForRedaction = it.key
                            }
                            activeCompanionKey = null
                        }
                    }
                }
            val toRevoke =
                lockedTarget
                    ?: activeCompanionKey.also {
                        if (it != null) {
                            lastKnownSecretForRedaction = it.key
                        }
                        activeCompanionKey = null
                    }
            if (toRevoke != null) {
                withTimeoutOrNull(REVOKE_TIMEOUT_MS) {
                    deleteKeyBestEffort(toRevoke.id)
                }
            }
        }
    }

    private sealed interface MintOutcome {
        data class Created(
            val managedKey: ManagedCompanionKey,
        ) : MintOutcome

        data class NotPermitted(
            val statusCode: Int,
            val detail: String? = null,
        ) : MintOutcome

        data class TransientFailure(
            val reason: String,
            val retryAfterSeconds: Long? = null,
        ) : MintOutcome
    }

    /**
     * Lists admin API keys across pages, collects stale `admin:monitor:read`-only keys matching
     * [companionLabel], and deletes them after pagination finishes so cursors stay stable.
     */
    private suspend fun pruneStaleCompanionKeys(): PruneOutcome {
        val validatedUrl =
            requireAllowedHttpOrigin(apiKeysUrl, allowedHttpOrigins).fold(
                ifLeft = { err -> return PruneOutcome.TransientFailure(err.message ?: "Origin not allowed") },
                ifRight = { url -> url },
            )
        var cursor: String? = null
        val seenCursors = HashSet<String>()
        val idsToDelete = LinkedHashSet<String>()

        repeat(MAX_API_KEYS_PRUNE_PAGES) { _ ->
            val response =
                Either
                    .catch {
                        httpClient.get(validatedUrl) {
                            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                            header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                            parameter("limit", API_KEYS_PAGE_LIMIT)
                            if (cursor != null) {
                                parameter("cursor", cursor)
                            }
                        }
                    }.fold(
                        ifLeft = { err ->
                            val redacted = redactSiloSecrets(err.message, config.apiKey)
                            logger.warn("Failed to list Silo admin API keys for orphan pruning: {}", redacted)
                            return PruneOutcome.TransientFailure(
                                "Failed to list Silo admin API keys: $redacted",
                            )
                        },
                        ifRight = { it },
                    )

            val failure = classifyListFailure(response)
            if (failure != null) return failure

            val body =
                Either
                    .catch { response.bodyAsText() }
                    .fold(
                        ifLeft = { err ->
                            return PruneOutcome.TransientFailure(
                                "Failed reading Silo admin API keys response: ${err::class.simpleName}",
                            )
                        },
                        ifRight = { it },
                    )
            val collection =
                Either
                    .catch { MiruJson.decodeFromString<SiloAdminApiKeyCollectionDto>(body) }
                    .fold(
                        ifLeft = { err ->
                            logger.warn(
                                "Failed to decode Silo admin API keys response ({}); skipping companion key mint",
                                err::class.simpleName,
                            )
                            return PruneOutcome.TransientFailure(
                                "Failed to decode Silo admin API keys response (${err::class.simpleName})",
                            )
                        },
                        ifRight = { it },
                    )

            for (item in collection.items.orEmpty()) {
                val id = item.id?.trim().orEmpty()
                val matchesManagedKey =
                    item.label == companionLabel && item.scopes.orEmpty() == listOf(SCOPE_ADMIN_MONITOR_READ)
                if (id.isNotEmpty() && matchesManagedKey && idsToDelete.size < MAX_PRUNE_DELETE_COUNT) {
                    idsToDelete.add(id)
                }
            }

            val nextCursor =
                if (collection.page?.hasMore == true) {
                    collection.page.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            if (nextCursor == null || !seenCursors.add(nextCursor)) {
                idsToDelete.forEach { deleteKeyBestEffort(it) }
                return PruneOutcome.Ok
            }
            cursor = nextCursor
        }
        idsToDelete.forEach { deleteKeyBestEffort(it) }
        return PruneOutcome.Ok
    }

    private suspend fun classifyListFailure(response: HttpResponse): PruneOutcome? {
        if (response.status.isSuccess()) return null
        val bodyText = Either.catch { response.bodyAsText() }.getOrNull()
        val detail = bodyText?.let { extractRedactedProblemDetail(it, config.apiKey) }
        return when (response.status) {
            HttpStatusCode.Unauthorized,
            HttpStatusCode.Forbidden,
            HttpStatusCode.NotFound,
            HttpStatusCode.MethodNotAllowed,
            -> {
                logger.debug(
                    "Primary Silo API key cannot list admin API keys (HTTP {}); skipping companion key provisioning",
                    response.status.value,
                )
                PruneOutcome.NotPermitted(response.status.value, detail)
            }

            HttpStatusCode.TooManyRequests -> {
                val retryAfter = parseRetryAfterSeconds(response.headers[HttpHeaders.RetryAfter])
                PruneOutcome.TransientFailure(
                    reason = "Silo rate-limited admin API key listing (HTTP 429)",
                    retryAfterSeconds = retryAfter,
                )
            }

            else -> {
                val suffix = detail?.let { ": $it" }.orEmpty()
                PruneOutcome.TransientFailure(
                    reason = "Silo returned HTTP ${response.status.value} while listing admin API keys$suffix",
                )
            }
        }
    }

    private suspend fun mintCompanionKey(): MintOutcome {
        val validatedUrl =
            requireAllowedHttpOrigin(apiKeysUrl, allowedHttpOrigins).fold(
                ifLeft = { err ->
                    logger.warn("Refusing Silo companion key request outside allowed origins: {}", err.message)
                    return MintOutcome.TransientFailure(err.message ?: "Origin not allowed")
                },
                ifRight = { it },
            )
        val payload =
            MiruJson.encodeToString(
                SiloAdminApiKeyCreateRequestDto(
                    label = companionLabel,
                    scopes = listOf(SCOPE_ADMIN_MONITOR_READ),
                ),
            )
        val response =
            Either
                .catch {
                    httpClient.post(validatedUrl) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }.fold(
                    ifLeft = { err ->
                        val redacted = redactSiloSecrets(err.message, config.apiKey)
                        logger.warn("Failed to mint Silo realtime companion key: {}", redacted)
                        return MintOutcome.TransientFailure("Failed to mint Silo realtime companion key: $redacted")
                    },
                    ifRight = { it },
                )

        if (!response.status.isSuccess()) {
            val detail =
                Either
                    .catch { response.bodyAsText() }
                    .getOrNull()
                    ?.let { extractRedactedProblemDetail(it, config.apiKey) }
            val suffix = detail?.let { ": $it" }.orEmpty()
            logger.warn(
                "Silo refused temporary realtime companion key creation (HTTP {}){}",
                response.status.value,
                suffix,
            )
            return when (response.status) {
                HttpStatusCode.Unauthorized,
                HttpStatusCode.Forbidden,
                HttpStatusCode.NotFound,
                HttpStatusCode.MethodNotAllowed,
                -> MintOutcome.NotPermitted(response.status.value, detail)

                HttpStatusCode.TooManyRequests ->
                    MintOutcome.TransientFailure(
                        reason = "Silo rate-limited realtime companion key creation (HTTP 429)",
                        retryAfterSeconds = parseRetryAfterSeconds(response.headers[HttpHeaders.RetryAfter]),
                    )

                else ->
                    MintOutcome.TransientFailure(
                        reason = "Silo returned HTTP ${response.status.value} while creating companion key$suffix",
                    )
            }
        }

        // Read & decode under NonCancellable so if the caller is cancelled right after POST 201,
        // we still extract created.id and best-effort delete it instead of leaking an orphan.
        val decoded =
            withContext(NonCancellable) {
                val body =
                    Either.catch { response.bodyAsText() }.getOrNull()
                        ?: return@withContext null
                Either
                    .catch { MiruJson.decodeFromString<SiloAdminApiKeyCreatedDto>(body) }
                    .fold(
                        ifLeft = { err ->
                            // Never log err.message here because JsonDecodingException includes raw JSON input.
                            logger.warn(
                                "Failed to decode Silo companion key response ({})",
                                err::class.simpleName,
                            )
                            null
                        },
                        ifRight = { it },
                    )
            } ?: return MintOutcome.TransientFailure("Failed to decode Silo companion key response")

        val id = decoded.id?.trim().orEmpty()
        val key = decoded.key?.trim().orEmpty()
        if (!currentCoroutineContext().isActive) {
            if (id.isNotEmpty()) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(REVOKE_TIMEOUT_MS) {
                        deleteKeyBestEffort(id)
                    }
                }
            }
            throw CancellationException("Silo companion key mint cancelled after creation")
        }
        if (id.isEmpty() || key.isEmpty()) {
            if (id.isNotEmpty()) {
                deleteKeyBestEffort(id)
            }
            logger.warn("Silo returned an incomplete companion key payload")
            return MintOutcome.TransientFailure("Silo returned an incomplete companion key payload")
        }
        return MintOutcome.Created(ManagedCompanionKey(id = id, key = key))
    }

    private suspend fun deleteKeyBestEffort(keyId: String) {
        val validId =
            CanonicalInputValidation.validateExternalId(keyId, "keyId").fold(
                ifLeft = {
                    logger.debug("Skipping Silo companion key delete for invalid keyId")
                    return
                },
                ifRight = { it },
            )
        val encodedId = CanonicalExternalUrl.encodeComponent(validId)
        val deleteUrl = "$apiKeysUrl/$encodedId"
        val validatedUrl =
            requireAllowedHttpOrigin(deleteUrl, allowedHttpOrigins).fold(
                ifLeft = { return },
                ifRight = { it },
            )
        Either
            .catch {
                val response =
                    httpClient.delete(validatedUrl) {
                        header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                        header(HttpHeaders.IfMatch, "*")
                    }
                Either.catch { response.bodyAsText() }.fold(ifLeft = {}, ifRight = {})
                if (!response.status.isSuccess() && response.status != HttpStatusCode.NotFound) {
                    logger.debug(
                        "Best-effort Silo companion key delete returned HTTP {} for keyId={}",
                        response.status.value,
                        validId,
                    )
                }
            }.onLeft { err ->
                logger.debug(
                    "Best-effort Silo companion key delete failed for keyId={}: {}",
                    validId,
                    redactSiloSecrets(err.message, config.apiKey),
                )
            }
    }
}

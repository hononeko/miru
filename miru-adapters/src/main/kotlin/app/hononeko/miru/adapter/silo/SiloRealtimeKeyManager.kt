package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.requireAllowedHttpOrigin
import app.hononeko.miru.domain.MiruJson
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private const val ADMIN_API_KEYS_PATH = "/api/v2/admin/api-keys"
private const val SCOPE_ADMIN_MONITOR_READ = "admin:monitor:read"
private const val COMPANION_KEY_LABEL_PREFIX = "Miru Realtime"
private const val COMPANION_LABEL_HASH_CHARS = 8
private const val API_KEYS_PAGE_LIMIT = 200
private const val MAX_API_KEYS_PRUNE_PAGES = 10
private const val REVOKE_TIMEOUT_MS = 2_000L

@Serializable
internal data class SiloAdminApiKeyCreateRequestDto(
    val label: String,
    val scopes: List<String>,
)

@Serializable
internal data class SiloAdminApiKeyCreatedDto(
    val id: String = "",
    val key: String = "",
    val label: String = "",
    val scopes: List<String> = emptyList(),
) {
    override fun toString(): String = "SiloAdminApiKeyCreatedDto(id=$id, key=***, label=$label, scopes=$scopes)"
}

@Serializable
internal data class SiloAdminApiKeyListItemDto(
    val id: String = "",
    val label: String = "",
    @SerialName("key_prefix") val keyPrefix: String = "",
    val scopes: List<String> = emptyList(),
)

@Serializable
internal data class SiloAdminApiKeyCollectionDto(
    val items: List<SiloAdminApiKeyListItemDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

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

/**
 * Manages a stateless, runtime-scoped `admin:monitor:read` Silo companion API key used solely to
 * mint `/api/v2/events/ws-ticket` handshakes when the primary Silo API key is an unscoped
 * administrator key (workaround for Silo-Server/silo-server#7221).
 *
 * - Primary keys that already hold `admin:monitor:read` (or future Silo versions that admit
 *   unscoped admin keys on `ws-ticket`) never invoke this manager.
 * - Before minting, any stale `admin:monitor:read`-only keys with the same deterministic
 *   per-instance label are deleted so ungraceful crashes never accumulate orphaned keys in Silo.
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

    private val logger = LoggerFactory.getLogger(SiloRealtimeKeyManager::class.java)
    private val baseUrl = config.baseUrl.trimEnd('/')
    private val apiKeysUrl = "$baseUrl$ADMIN_API_KEYS_PATH"
    private val mutex = Mutex()

    internal val companionLabel: String = buildSiloRealtimeCompanionLabel(config.clientIdentifier, baseUrl)

    @Volatile
    private var activeCompanionKey: ManagedCompanionKey? = null

    val isUsingManagedCompanionKey: Boolean
        get() = activeCompanionKey != null

    fun activeKeyOrNull(): String? = activeCompanionKey?.key

    fun currentSecretToRedact(): String? = activeCompanionKey?.key

    /**
     * Returns the active companion key or mints a fresh `admin:monitor:read` key using the primary
     * unscoped admin API key. Returns `null` if the primary key cannot manage admin API keys or
     * if Silo refuses creation (e.g., scoped primary key or demo mode).
     */
    suspend fun ensureCompanionKey(forceRemint: Boolean = false): String? =
        mutex.withLock {
            if (!forceRemint) {
                activeCompanionKey?.key?.let { return@withLock it }
            } else {
                val previous = activeCompanionKey
                activeCompanionKey = null
                if (previous != null) {
                    deleteKeyBestEffort(previous.id)
                }
            }

            if (!pruneStaleCompanionKeys()) {
                return@withLock null
            }

            val minted = mintCompanionKey() ?: return@withLock null
            activeCompanionKey = minted
            logger.info(
                "Provisioned temporary Silo realtime companion key (scope={}, keyId={}, label={})",
                SCOPE_ADMIN_MONITOR_READ,
                minted.id,
                companionLabel,
            )
            minted.key
        }

    /** Clears the in-memory companion key cache without contacting Silo (e.g., after WS close 4002). */
    suspend fun invalidateCachedKey() {
        mutex.withLock {
            activeCompanionKey = null
        }
    }

    /** Best-effort revokes the active companion key on stop, reload, or disconnect. */
    suspend fun revokeActiveKey() {
        withContext(NonCancellable) {
            withTimeoutOrNull(REVOKE_TIMEOUT_MS) {
                val toRevoke =
                    mutex.withLock {
                        activeCompanionKey.also { activeCompanionKey = null }
                    }
                if (toRevoke != null) {
                    deleteKeyBestEffort(toRevoke.id)
                }
            }
        }
    }

    /**
     * Lists admin API keys and removes any stale `admin:monitor:read`-only keys matching
     * [companionLabel]. Returns `false` if Silo explicitly rejects credential management with
     * `401`/`403` so the caller can avoid an unnecessary `POST`.
     */
    private suspend fun pruneStaleCompanionKeys(): Boolean {
        var cursor: String? = null
        val seenCursors = HashSet<String>()
        repeat(MAX_API_KEYS_PRUNE_PAGES) { _ ->
            val validatedUrl =
                requireAllowedHttpOrigin(apiKeysUrl, allowedHttpOrigins).fold(
                    ifLeft = { return false },
                    ifRight = { url -> url },
                )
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
                    }.getOrNull()
                    ?: return true

            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                logger.debug(
                    "Primary Silo API key cannot list admin API keys (HTTP {}); skipping companion key provisioning",
                    response.status.value,
                )
                return false
            }
            if (!response.status.isSuccess()) {
                return true
            }
            val collection =
                Either
                    .catch {
                        MiruJson.decodeFromString<SiloAdminApiKeyCollectionDto>(response.bodyAsText())
                    }.getOrNull()
                    ?: return true

            for (item in collection.items) {
                val id = item.id.trim()
                if (id.isNotEmpty() && item.label == companionLabel && item.scopes == listOf(SCOPE_ADMIN_MONITOR_READ)) {
                    deleteKeyBestEffort(id)
                }
            }

            val nextCursor =
                if (collection.page?.hasMore == true) {
                    collection.page.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            if (nextCursor == null || !seenCursors.add(nextCursor)) {
                return true
            }
            cursor = nextCursor
        }
        return true
    }

    private suspend fun mintCompanionKey(): ManagedCompanionKey? {
        val validatedUrl =
            requireAllowedHttpOrigin(apiKeysUrl, allowedHttpOrigins).fold(
                ifLeft = { err ->
                    logger.warn("Refusing Silo companion key request outside allowed origins: {}", err.message)
                    return null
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
                        logger.warn(
                            "Failed to mint Silo realtime companion key: {}",
                            redactSiloSecrets(err.message, config.apiKey),
                        )
                        return null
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
            return null
        }

        val created =
            Either
                .catch {
                    MiruJson.decodeFromString<SiloAdminApiKeyCreatedDto>(response.bodyAsText())
                }.fold(
                    ifLeft = { err ->
                        logger.warn(
                            "Failed to decode Silo companion key response: {}",
                            redactSiloSecrets(err.message, config.apiKey),
                        )
                        return null
                    },
                    ifRight = { it },
                )

        val id = created.id.trim()
        val key = created.key.trim()
        if (id.isEmpty() || key.isEmpty()) {
            logger.warn("Silo returned an incomplete companion key payload")
            return null
        }
        return ManagedCompanionKey(id = id, key = key)
    }

    private suspend fun deleteKeyBestEffort(keyId: String) {
        val encodedId = URLEncoder.encode(keyId, StandardCharsets.UTF_8)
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
                if (!response.status.isSuccess() && response.status != HttpStatusCode.NotFound) {
                    logger.debug(
                        "Best-effort Silo companion key delete returned HTTP {} for keyId={}",
                        response.status.value,
                        keyId,
                    )
                }
            }.onLeft { err ->
                logger.debug(
                    "Best-effort Silo companion key delete failed for keyId={}: {}",
                    keyId,
                    redactSiloSecrets(err.message, config.apiKey),
                )
            }
    }
}

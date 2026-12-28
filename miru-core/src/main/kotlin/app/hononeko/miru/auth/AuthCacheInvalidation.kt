package app.hononeko.miru.auth

/**
 * Compact, bounded cross-replica authentication invalidation signal distributed across HA replicas
 * (for example via PostgreSQL `LISTEN/NOTIFY`).
 */
sealed interface AuthCacheInvalidationMessage {
    /** Invalidates a single hashed credential (`SESSION`, `API_KEY`, or `NO_AUTH`). */
    data class CredentialRevoked(
        val kind: String,
        val credentialHash: String,
    ) : AuthCacheInvalidationMessage {
        override fun toString(): String = "CredentialRevoked(kind=$kind, credentialHash=***)"
    }

    /** Invalidates all cached sessions belonging to [accountId]. */
    data class AccountSessionsRevoked(
        val accountId: String,
    ) : AuthCacheInvalidationMessage

    /** Invalidates cached principal entries for [accountId] (role, disabled, profile, or auth changes). */
    data class AccountChanged(
        val accountId: String,
    ) : AuthCacheInvalidationMessage

    /** Invalidates cached principal entries for [accountId] and the media-user links snapshot. */
    data class AccountLinksChanged(
        val accountId: String,
    ) : AuthCacheInvalidationMessage

    /** Clears all auth principal and media-user link caches across replicas (fail-closed fallback). */
    data object AllInvalidated : AuthCacheInvalidationMessage
}

/**
 * Compact wire codec for [AuthCacheInvalidationMessage], staying well under PostgreSQL's
 * 8,000-byte `NOTIFY` payload limit and failing closed to [AuthCacheInvalidationMessage.AllInvalidated]
 * on oversized, unknown, or malformed payloads.
 */
object AuthCacheInvalidationCodec {
    const val MAX_PAYLOAD_BYTES: Int = 1_024
    const val DEFAULT_CHANNEL: String = "miru_auth_invalidation"

    private const val PREFIX_SESSION = "S:"
    private const val PREFIX_API_KEY = "K:"
    private const val PREFIX_NO_AUTH = "N:"
    private const val PREFIX_ACCOUNT_SESSIONS = "AS:"
    private const val PREFIX_ACCOUNT_CHANGED = "AC:"
    private const val PREFIX_ACCOUNT_LINKS = "AL:"
    private const val PAYLOAD_ALL = "ALL"

    private const val KIND_SESSION = "SESSION"
    private const val KIND_API_KEY = "API_KEY"
    private const val KIND_NO_AUTH = "NO_AUTH"

    fun encode(message: AuthCacheInvalidationMessage): String {
        val candidate =
            when (message) {
                is AuthCacheInvalidationMessage.CredentialRevoked -> {
                    val prefix =
                        when (message.kind.uppercase()) {
                            KIND_SESSION -> PREFIX_SESSION
                            KIND_API_KEY -> PREFIX_API_KEY
                            KIND_NO_AUTH -> PREFIX_NO_AUTH
                            else -> return PAYLOAD_ALL
                        }
                    "$prefix${message.credentialHash}"
                }
                is AuthCacheInvalidationMessage.AccountSessionsRevoked -> "$PREFIX_ACCOUNT_SESSIONS${message.accountId}"
                is AuthCacheInvalidationMessage.AccountChanged -> "$PREFIX_ACCOUNT_CHANGED${message.accountId}"
                is AuthCacheInvalidationMessage.AccountLinksChanged -> "$PREFIX_ACCOUNT_LINKS${message.accountId}"
                AuthCacheInvalidationMessage.AllInvalidated -> PAYLOAD_ALL
            }
        return if (isSafeBoundedPayload(candidate)) candidate else PAYLOAD_ALL
    }

    fun decode(payload: String?): AuthCacheInvalidationMessage {
        if (payload.isNullOrEmpty() || !isSafeBoundedPayload(payload)) {
            return AuthCacheInvalidationMessage.AllInvalidated
        }
        return when {
            payload == PAYLOAD_ALL -> AuthCacheInvalidationMessage.AllInvalidated
            payload.startsWith(PREFIX_SESSION) ->
                credentialOrAll(KIND_SESSION, payload.removePrefix(PREFIX_SESSION))
            payload.startsWith(PREFIX_API_KEY) ->
                credentialOrAll(KIND_API_KEY, payload.removePrefix(PREFIX_API_KEY))
            payload.startsWith(PREFIX_NO_AUTH) ->
                credentialOrAll(KIND_NO_AUTH, payload.removePrefix(PREFIX_NO_AUTH))
            payload.startsWith(PREFIX_ACCOUNT_SESSIONS) ->
                accountIdOrAll(payload.removePrefix(PREFIX_ACCOUNT_SESSIONS)) {
                    AuthCacheInvalidationMessage.AccountSessionsRevoked(it)
                }
            payload.startsWith(PREFIX_ACCOUNT_CHANGED) ->
                accountIdOrAll(payload.removePrefix(PREFIX_ACCOUNT_CHANGED)) {
                    AuthCacheInvalidationMessage.AccountChanged(it)
                }
            payload.startsWith(PREFIX_ACCOUNT_LINKS) ->
                accountIdOrAll(payload.removePrefix(PREFIX_ACCOUNT_LINKS)) {
                    AuthCacheInvalidationMessage.AccountLinksChanged(it)
                }
            else -> AuthCacheInvalidationMessage.AllInvalidated
        }
    }

    private fun credentialOrAll(
        kind: String,
        hash: String,
    ): AuthCacheInvalidationMessage =
        if (hash.isNotBlank()) {
            AuthCacheInvalidationMessage.CredentialRevoked(kind, hash)
        } else {
            AuthCacheInvalidationMessage.AllInvalidated
        }

    private fun accountIdOrAll(
        accountId: String,
        factory: (String) -> AuthCacheInvalidationMessage,
    ): AuthCacheInvalidationMessage =
        if (accountId.isNotBlank()) {
            factory(accountId)
        } else {
            AuthCacheInvalidationMessage.AllInvalidated
        }

    private fun isSafeBoundedPayload(value: String): Boolean {
        if (value.isEmpty() || value.any { it.isISOControl() }) return false
        return value.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES
    }
}

/**
 * Cross-replica auth cache invalidation bus tracking listener health so HA replicas fail closed
 * (bypassing caches and clearing stale entries) whenever the invalidation channel disconnects
 * or reconnects.
 */
interface AuthCacheInvalidationBus : AutoCloseable {
    /** `true` only while the underlying listener connection is healthy and actively subscribed. */
    val isHealthy: Boolean

    /** Starts the background listener loop (idempotent). */
    fun start()

    /** Stops the background listener loop and releases dedicated connections (idempotent). */
    suspend fun stop()

    /** Subscribes to decoded invalidation messages. Returns an unregister callback. */
    fun addMessageListener(listener: (AuthCacheInvalidationMessage) -> Unit): () -> Unit

    /**
     * Subscribes to listener health transitions (`false` on disconnect/shutdown, `true` right
     * before caches are re-enabled on reconnect) so caches clear fail-closed on every blip.
     * Returns an unregister callback.
     */
    fun addHealthListener(listener: (Boolean) -> Unit): () -> Unit

    override fun close() = Unit
}

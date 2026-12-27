package app.hononeko.miru.persistence.model

/**
 * Singleton (`id = 1`) persisted Web Push VAPID keypair (`web_push_config`).
 * The private key is stored encrypted via [app.hononeko.miru.auth.CredentialCrypto] and redacted in `toString()`.
 */
data class WebPushVapidConfigRecord(
    val publicKey: String,
    val encryptedPrivateKey: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    override fun toString(): String =
        "WebPushVapidConfigRecord(publicKey=$publicKey, encryptedPrivateKey=***, " +
            "createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"
}

/**
 * Persisted browser Web Push subscription bound to one interactive Miru account (`web_push_subscriptions`).
 * Subscriber ECDH (`p256dh`) and `auth` keys are stored encrypted and redacted in `toString()`.
 */
data class WebPushSubscriptionRecord(
    val id: String,
    val accountId: String,
    val endpoint: String,
    val endpointHash: String,
    val encryptedKeys: String,
    val userAgent: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastSuccessAtMs: Long? = null,
    val failureCount: Int = 0,
) {
    override fun toString(): String =
        "WebPushSubscriptionRecord(id=$id, accountId=$accountId, endpointHash=$endpointHash, " +
            "encryptedKeys=***, userAgent=$userAgent, createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs, " +
            "lastSuccessAtMs=$lastSuccessAtMs, failureCount=$failureCount)"
}

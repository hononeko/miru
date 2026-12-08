package app.hononeko.miru.auth.oidc

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.serialization.json.JsonObject
import java.io.Closeable

/**
 * Port for OpenID Connect discovery, token exchange, ID token verification, and UserInfo calls.
 */
interface OidcClientPort : Closeable {
    suspend fun getDiscovery(): Either<MiruError, OidcDiscoveryDocument>

    suspend fun verifyIdToken(
        idToken: String,
        expectedNonce: String?,
    ): Either<MiruError, OidcIdTokenClaims>

    suspend fun exchangeCode(
        code: String,
        codeVerifier: String,
    ): Either<MiruError, OidcTokenResponse>

    suspend fun fetchUserInfo(accessToken: String): Either<MiruError, JsonObject?>
}

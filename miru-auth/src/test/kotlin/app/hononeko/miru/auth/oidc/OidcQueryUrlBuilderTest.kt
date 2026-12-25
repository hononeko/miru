package app.hononeko.miru.auth.oidc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class OidcQueryUrlBuilderTest :
    FunSpec({
        fun decodeQuery(url: String): Map<String, String> {
            val rawQuery = URI(url).rawQuery.orEmpty()
            if (rawQuery.isEmpty()) return emptyMap()
            return rawQuery.split("&").associate { pair ->
                val idx = pair.indexOf('=')
                val k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8)
                val v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
                k to v
            }
        }

        test("appends percent-encoded parameters to plain endpoints with RFC 3986 space encoding") {
            val built =
                OidcAuthService.appendQueryParameters(
                    baseUrl = "https://idp.example.com/oauth2/authorize",
                    params =
                        listOf(
                            "response_type" to "code",
                            "scope" to "openid profile email",
                            "redirect_uri" to "https://miru.example.com/api/v1/auth/oidc/callback",
                        ),
                )

            built shouldBe
                "https://idp.example.com/oauth2/authorize" +
                "?response_type=code" +
                "&scope=openid%20profile%20email" +
                "&redirect_uri=https%3A%2F%2Fmiru.example.com%2Fapi%2Fv1%2Fauth%2Foidc%2Fcallback"
            decodeQuery(built) shouldBe
                mapOf(
                    "response_type" to "code",
                    "scope" to "openid profile email",
                    "redirect_uri" to "https://miru.example.com/api/v1/auth/oidc/callback",
                )
        }

        test("preserves existing query parameters, trailing separators, and URL fragments") {
            val withExisting =
                OidcAuthService.appendQueryParameters(
                    baseUrl = "https://idp.example.com/auth?tenant=home#login",
                    params = listOf("client_id" to "miru-web", "state" to "abc+123/="),
                )
            val uri = URI(withExisting)
            uri.fragment shouldBe "login"
            decodeQuery(withExisting) shouldBe
                mapOf(
                    "tenant" to "home",
                    "client_id" to "miru-web",
                    "state" to "abc+123/=",
                )

            OidcAuthService.appendQueryParameters(
                baseUrl = "https://idp.example.com/auth?",
                params = listOf("a" to "1"),
            ) shouldBe "https://idp.example.com/auth?a=1"

            OidcAuthService.appendQueryParameters(
                baseUrl = "https://idp.example.com/auth?x=0&",
                params = listOf("a" to "1"),
            ) shouldBe "https://idp.example.com/auth?x=0&a=1"

            OidcAuthService.appendQueryParameters(
                baseUrl = "https://idp.example.com/auth",
                params = emptyList(),
            ) shouldBe "https://idp.example.com/auth"
        }
    })

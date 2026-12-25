package app.hononeko.miru.domain

import app.hononeko.miru.auth.TestCredentials
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.URLEncoder

class UrlRedactorTest :
    FunSpec({
        test("redactUrl strips query strings, fragments, and userinfo") {
            val user = TestCredentials.username()
            val password = TestCredentials.password()
            val apiKey = TestCredentials.apiKey()
            UrlRedactor.redactUrl("https://$user:$password@music.local:4533/rest/ping?apiKey=$apiKey&v=1.16.1#frag") shouldBe
                "https://***@music.local:4533/rest/ping?***"
            val trickyPassword = "${TestCredentials.password()}@1#2%3"
            UrlRedactor.redactUrl("https://$user:$trickyPassword@music.local:4533/rest/ping?apiKey=$apiKey#frag") shouldBe
                "https://***@music.local:4533/rest/ping?***"
            UrlRedactor.redactUrl("http://music.local:4533/rest/ping") shouldBe
                "http://music.local:4533/rest/ping"
            UrlRedactor.redactUrl("   ") shouldBe ""
        }

        test("redactQuerySecrets scrubs apiKey, t, s, p, and jwt while preserving non-secret params") {
            val subsonicToken = TestCredentials.token(prefix = "md5")
            val subsonicSalt = TestCredentials.token(prefix = "salt", byteLength = 8)
            val subsonicUrl =
                "http://navidrome.local:4533/rest/getNowPlaying?u=alice&t=$subsonicToken&s=$subsonicSalt&v=1.16.1&c=miru&f=json"
            val redactedSubsonic = UrlRedactor.redactQuerySecrets(subsonicUrl)
            redactedSubsonic shouldBe
                "http://navidrome.local:4533/rest/getNowPlaying?u=alice&t=***&s=***&v=1.16.1&c=miru&f=json"
            redactedSubsonic shouldNotContain subsonicToken
            redactedSubsonic shouldNotContain subsonicSalt

            val apiKey = TestCredentials.apiKey()
            val apiKeyUrl = "https://music.local/rest/ping?apiKey=$apiKey&v=1.16.1&f=json"
            val redactedApiKey = UrlRedactor.redactQuerySecrets(apiKeyUrl)
            redactedApiKey shouldBe "https://music.local/rest/ping?apiKey=***&v=1.16.1&f=json"
            redactedApiKey shouldNotContain apiKey

            val hexPassword = TestCredentials.jellyfinApiKey()
            val plaintextPasswordUrl = "http://subsonic.local/rest/ping?u=bob&p=enc:$hexPassword&v=1.16.1"
            val redactedPassword = UrlRedactor.redactQuerySecrets(plaintextPasswordUrl)
            redactedPassword shouldBe "http://subsonic.local/rest/ping?u=bob&p=***&v=1.16.1"
            redactedPassword shouldNotContain hexPassword

            val user = TestCredentials.username()
            val password = TestCredentials.password()
            val jwt = TestCredentials.jwt()
            val sseJwtUrl = "http://$user:$password@navidrome.local:4533/api/events?jwt=$jwt&stream=1"
            val redactedJwt = UrlRedactor.redactQuerySecrets(sseJwtUrl)
            redactedJwt shouldBe "http://***@navidrome.local:4533/api/events?jwt=***&stream=1"
            redactedJwt shouldNotContain jwt.substringBefore('.')
            redactedJwt shouldNotContain "$user:$password"

            val trickyPassword = "${TestCredentials.password()}@1#2%3"
            val trickyUrl = "http://$user:$trickyPassword@navidrome.local:4533/api/events?jwt=$jwt&stream=1"
            UrlRedactor.redactQuerySecrets(trickyUrl) shouldBe
                "http://***@navidrome.local:4533/api/events?jwt=***&stream=1"
        }

        test("redactUrl and redactQuerySecrets scrub X-Plex-Token, X-Emby-Token, X-MediaBrowser-Token, X-Api-Key, and ws(s) userinfo") {
            val user = TestCredentials.username(seed = "ws-user")
            val password = TestCredentials.password(seed = "ws-pass")
            val plexToken = TestCredentials.plexToken(seed = "url-plex")
            val embyToken = TestCredentials.jellyfinApiKey(seed = "url-emby")
            val mbToken = TestCredentials.token(prefix = "mb", seed = "url-mb")
            val apiKey = TestCredentials.apiKey(seed = "url-x-api-key")

            val wsPlexUrl = "wss://$user:$password@plex.local:32400/:/websockets/notifications?X-Plex-Token=$plexToken&foo=1"
            UrlRedactor.redactUrl(wsPlexUrl) shouldBe "wss://***@plex.local:32400/:/websockets/notifications?***"
            val redactedPlex = UrlRedactor.redactQuerySecrets(wsPlexUrl)
            redactedPlex shouldBe "wss://***@plex.local:32400/:/websockets/notifications?X-Plex-Token=***&foo=1"
            redactedPlex shouldNotContain password
            redactedPlex shouldNotContain plexToken

            val wsJellyfinUrl =
                "ws://$user:$password@jf.local:8096/socket?x-emby-token=$embyToken&X-MediaBrowser-Token=$mbToken&x-api-key=$apiKey&v=1"
            UrlRedactor.redactUrl(wsJellyfinUrl) shouldBe "ws://***@jf.local:8096/socket?***"
            val redactedJf = UrlRedactor.redactQuerySecrets(wsJellyfinUrl)
            redactedJf shouldBe "ws://***@jf.local:8096/socket?x-emby-token=***&X-MediaBrowser-Token=***&x-api-key=***&v=1"
            redactedJf shouldNotContain password
            redactedJf shouldNotContain embyToken
            redactedJf shouldNotContain mbToken
            redactedJf shouldNotContain apiKey
        }

        test("redactQuerySecrets does not corrupt unrelated parameter names, emails, or prose") {
            val message = "Request failed for status=ok&timeout=5&port=4533&sort=asc&page=2"
            UrlRedactor.redactQuerySecrets(message) shouldBe message

            val withEmail = "Failed GET http://music.local/path for admin@example.com"
            UrlRedactor.redactQuerySecrets(withEmail) shouldBe withEmail

            val queryEmail = "http://music.local?email=alice@example.com"
            UrlRedactor.redactQuerySecrets(queryEmail) shouldBe queryEmail

            val fragmentEmail = "https://music.local#email@example.com"
            UrlRedactor.redactQuerySecrets(fragmentEmail) shouldBe fragmentEmail
        }

        test("sanitizeErrorText scrubs query secrets, URL-encoded secrets, and explicit secret literals") {
            val secretWithSpecials = "${TestCredentials.token(byteLength = 6)}@+=/ 1"
            val formEncoded = URLEncoder.encode(secretWithSpecials, Charsets.UTF_8)
            val pctEncoded = formEncoded.replace("+", "%20")
            val jwt = TestCredentials.jwt()
            val apiKey = TestCredentials.apiKey()
            val token = TestCredentials.token()
            val raw =
                "Failed GET http://music.local/api/events?jwt=$jwt&apiKey=$apiKey&token=$token" +
                    " with Bearer $secretWithSpecials and encoded=$formEncoded and pct=$pctEncoded"
            val sanitized = UrlRedactor.sanitizeErrorText(raw, listOf(secretWithSpecials))
            sanitized shouldNotContain jwt
            sanitized shouldNotContain apiKey
            sanitized shouldNotContain token
            sanitized shouldNotContain secretWithSpecials
            sanitized shouldNotContain formEncoded
            sanitized shouldNotContain pctEncoded
            sanitized shouldContain "jwt=***"
            sanitized shouldContain "apiKey=***"
            sanitized shouldContain "token=***"
        }

        test("sanitizeErrorMessage applies custom fallbacks, redacts secrets and URLs, strips control chars, and bounds length") {
            UrlRedactor.sanitizeErrorMessage(null, fallback = "Unknown S3 error") shouldBe "Unknown S3 error"
            UrlRedactor.sanitizeErrorMessage("   ", fallback = "Unknown backup error") shouldBe "Unknown backup error"
            UrlRedactor.sanitizeErrorMessage(null) shouldBe "Unknown error"
            UrlRedactor.sanitizeErrorMessage("\u0007\u007F", fallback = "Empty input", sanitizedEmptyFallback = "Stripped") shouldBe
                "Stripped"

            val secret = TestCredentials.apiKey(seed = "url-redactor-err")
            val raw = "POST https://user:pw@s3.local:9000/bucket?X-Amz-Signature=sig123\r\nfailed\twith $secret\u0007!"
            val cleaned = UrlRedactor.sanitizeErrorMessage(raw, fallback = "S3 failed", secretsToRedact = listOf(secret, " "))
            cleaned shouldBe "POST https://***@s3.local:9000/bucket?*** failed with ***!"
            cleaned shouldNotContain secret
            cleaned shouldNotContain "sig123"
            cleaned shouldNotContain "user:pw"

            val longMsg = "x".repeat(600)
            val truncated = UrlRedactor.sanitizeErrorMessage(longMsg, fallback = "fallback", maxLength = 32)
            truncated.length shouldBe 32
            truncated shouldBe "${"x".repeat(31)}…"
        }

        test("MediaRatingKey allows prefixed provider keys with colons and rejects traversal or separators") {
            MediaRatingKey.isValid("12345") shouldBe true
            MediaRatingKey.isValid("album:al-42") shouldBe true
            MediaRatingKey.isValid("artist:ar_1.2") shouldBe true
            MediaRatingKey.isValid("track:tr-9") shouldBe true
            MediaRatingKey.isValid("") shouldBe false
            MediaRatingKey.isValid("../secret") shouldBe false
            MediaRatingKey.isValid("album:a..b") shouldBe false
            MediaRatingKey.isValid("bad/key") shouldBe false
            MediaRatingKey.isValid("bad key") shouldBe false
        }
    })

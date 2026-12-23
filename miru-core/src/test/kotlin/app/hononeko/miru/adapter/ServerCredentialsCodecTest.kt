package app.hononeko.miru.adapter

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf

class ServerCredentialsCodecTest :
    FunSpec({
        test("encodes ordinary Token as raw plaintext for rolling-update compatibility and decodes legacy tokens") {
            val rawToken = TestCredentials.plexToken()
            val encoded = ServerCredentialsCodec.encode(ServerCredentials.Token(rawToken))
            encoded shouldBe rawToken
            ServerCredentialsCodec.decode(encoded).shouldBeRight() shouldBe ServerCredentials.Token(rawToken)
        }

        test("wraps Token colliding with envelope prefix so round-trip stays lossless") {
            val collidingToken = "${ServerCredentialsCodec.ENVELOPE_V1_PREFIX}${TestCredentials.token()}"
            val encoded = ServerCredentialsCodec.encode(ServerCredentials.Token(collidingToken))
            encoded shouldStartWith ServerCredentialsCodec.ENVELOPE_V1_PREFIX
            ServerCredentialsCodec.decode(encoded).shouldBeRight() shouldBe ServerCredentials.Token(collidingToken)
        }

        test("round-trips UsernamePassword credentials while preserving password whitespace") {
            val username = TestCredentials.username(prefix = "navi")
            val rawPassword = TestCredentials.password()
            val paddedPassword = " $rawPassword "

            val encoded = ServerCredentialsCodec.encode(ServerCredentials.UsernamePassword(username, paddedPassword))
            encoded shouldStartWith ServerCredentialsCodec.ENVELOPE_V1_PREFIX

            val decoded = ServerCredentialsCodec.decode(encoded).shouldBeRight()
            decoded shouldBe ServerCredentials.UsernamePassword(username, paddedPassword)
        }

        test("fails closed on malformed, incomplete, or unknown envelope payloads without leaking secrets") {
            val secret = TestCredentials.password()

            val malformed =
                ServerCredentialsCodec
                    .decode("${ServerCredentialsCodec.ENVELOPE_V1_PREFIX}{not-json:$secret")
                    .shouldBeLeft()
            malformed.shouldBeInstanceOf<MiruError.ValidationError>()
            malformed.message shouldNotContain secret

            val missingToken =
                ServerCredentialsCodec
                    .decode("""${ServerCredentialsCodec.ENVELOPE_V1_PREFIX}{"type":"token","token":""}""")
                    .shouldBeLeft()
            missingToken.shouldBeInstanceOf<MiruError.ValidationError>()
            missingToken.message shouldContain "token"

            val prefix = ServerCredentialsCodec.ENVELOPE_V1_PREFIX
            val missingUsername =
                ServerCredentialsCodec
                    .decode("""$prefix{"type":"username_password","username":"  ","password":"$secret"}""")
                    .shouldBeLeft()
            missingUsername.shouldBeInstanceOf<MiruError.ValidationError>()
            missingUsername.message shouldContain "username"
            missingUsername.message shouldNotContain secret

            val missingPassword =
                ServerCredentialsCodec
                    .decode("""${ServerCredentialsCodec.ENVELOPE_V1_PREFIX}{"type":"username_password","username":"alice","password":""}""")
                    .shouldBeLeft()
            missingPassword.shouldBeInstanceOf<MiruError.ValidationError>()
            missingPassword.message shouldContain "password"

            val unknownType =
                ServerCredentialsCodec
                    .decode("""${ServerCredentialsCodec.ENVELOPE_V1_PREFIX}{"type":"oauth2_refresh","token":"$secret"}""")
                    .shouldBeLeft()
            unknownType.shouldBeInstanceOf<MiruError.ValidationError>()
            unknownType.message shouldContain "oauth2_refresh"
            unknownType.message shouldNotContain secret
        }
    })

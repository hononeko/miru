package app.hononeko.miru.http.auth

import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import java.io.IOException

class InboundWebhookAuthPluginTest :
    FunSpec({
        test("hasUnsupportedContentEncoding allows empty or identity and rejects compressed encodings") {
            hasUnsupportedContentEncoding(emptyList()) shouldBe false
            hasUnsupportedContentEncoding(listOf("identity")) shouldBe false
            hasUnsupportedContentEncoding(listOf("IDENTITY, identity")) shouldBe false
            hasUnsupportedContentEncoding(listOf("gzip")) shouldBe true
            hasUnsupportedContentEncoding(listOf("identity, br")) shouldBe true
            hasUnsupportedContentEncoding(listOf("   ")) shouldBe true
        }

        test("readBoundedChannel reads up to maxBodyBytes, rejects oversize with 413, and maps IOException to 400") {
            val exact = ByteArray(16) { it.toByte() }
            readBoundedChannel(ByteReadChannel(exact), maxBodyBytes = 16L).shouldBeRight() shouldBe exact

            val oversize = ByteArray(17) { it.toByte() }
            readBoundedChannel(ByteReadChannel(oversize), maxBodyBytes = 16L)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.PayloadTooLarge>()

            val broken = ByteChannel(autoFlush = true)
            broken.cancel(IOException("truncated chunked stream"))
            readBoundedChannel(broken, maxBodyBytes = 16L)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }
    })

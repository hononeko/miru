package app.hononeko.miru.backup

import app.hononeko.miru.artwork.DnsResolver
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.net.InetAddress

class S3EndpointUrlSafetyTest :
    FunSpec({
        test("validateEndpoint blocks loopback, cloud metadata, userinfo, query strings, and non-HTTP schemes") {
            S3EndpointUrlSafety.validateEndpoint("http://127.0.0.1:9000").shouldBeLeft()
            S3EndpointUrlSafety.validateEndpoint("http://localhost:9000").shouldBeLeft()
            S3EndpointUrlSafety.validateEndpoint("http://169.254.169.254").shouldBeLeft()
            S3EndpointUrlSafety.validateEndpoint("https://user:pass@s3.us-east-1.amazonaws.com").shouldBeLeft()
            S3EndpointUrlSafety.validateEndpoint("https://s3.us-east-1.amazonaws.com?foo=bar").shouldBeLeft()
            S3EndpointUrlSafety.validateEndpoint("file:///etc/passwd").shouldBeLeft()
        }

        test("validateEndpoint allows AWS S3, Cloudflare R2, Backblaze B2, and RFC1918 / Kubernetes cluster S3") {
            S3EndpointUrlSafety.validateEndpoint("https://s3.us-east-1.amazonaws.com/").shouldBeRight() shouldBe
                "https://s3.us-east-1.amazonaws.com"
            S3EndpointUrlSafety.validateEndpoint("http://192.168.1.50:9000").shouldBeRight() shouldBe
                "http://192.168.1.50:9000"
            S3EndpointUrlSafety.validateEndpoint("http://minio.storage.svc:9000").shouldBeRight() shouldBe
                "http://minio.storage.svc:9000"
        }

        test("resolveAndValidateEndpointHost blocks DNS rebinding to loopback or metadata IPs") {
            val rebindingResolver = DnsResolver { listOf(InetAddress.getByName("169.254.169.254")) }
            S3EndpointUrlSafety
                .resolveAndValidateEndpointHost("https://evil.example.com", rebindingResolver)
                .shouldBeLeft()

            val lanResolver = DnsResolver { listOf(InetAddress.getByName("10.42.0.15")) }
            S3EndpointUrlSafety
                .resolveAndValidateEndpointHost("http://minio.storage.svc:9000", lanResolver)
                .shouldBeRight()
        }

        test("validates bucket names, regions, and normalizes prefixes") {
            S3EndpointUrlSafety.validateBucket("miru-backups-01").shouldBeRight() shouldBe "miru-backups-01"
            S3EndpointUrlSafety.validateBucket("UPPERCASE").shouldBeLeft()
            S3EndpointUrlSafety.validateBucket("192.168.1.1").shouldBeLeft()
            S3EndpointUrlSafety.validateBucket("a..b").shouldBeLeft()

            S3EndpointUrlSafety.validateRegion("us-east-1").shouldBeRight() shouldBe "us-east-1"
            S3EndpointUrlSafety.validateRegion("auto").shouldBeRight() shouldBe "auto"
            S3EndpointUrlSafety.validateRegion("bad region!").shouldBeLeft()

            S3EndpointUrlSafety.normalizePrefix("miru/backups").shouldBeRight() shouldBe "miru/backups/"
            S3EndpointUrlSafety.normalizePrefix("/miru/backups/").shouldBeRight() shouldBe "miru/backups/"
            S3EndpointUrlSafety.normalizePrefix("").shouldBeRight() shouldBe ""
            S3EndpointUrlSafety.normalizePrefix("miru/../secret").shouldBeLeft()
        }

        test("validateAddressingStyle requires forcePathStyle for IPv4 and IPv6 literal endpoints") {
            val ipv4Err = S3EndpointUrlSafety.validateAddressingStyle("http://10.10.1.218:8333", false).shouldBeLeft()
            ipv4Err.fieldErrors["forcePathStyle"] shouldBe "must be enabled for IP address endpoints"

            S3EndpointUrlSafety.validateAddressingStyle("http://10.10.1.218:8333", true).shouldBeRight()
            S3EndpointUrlSafety.validateAddressingStyle("http://[fd00::1]:8333", false).shouldBeLeft()
            S3EndpointUrlSafety.validateAddressingStyle("http://[fd00::1]:8333", true).shouldBeRight()
            S3EndpointUrlSafety.validateAddressingStyle("https://s3.us-east-1.amazonaws.com", false).shouldBeRight()
        }
    })

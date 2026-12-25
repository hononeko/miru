package app.hononeko.miru.backup

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.InetAddress

class S3EndpointUrlSafetyTest :
    FunSpec({
        test("validateEndpoint blocks loopback, cloud metadata, userinfo, query strings, and non-HTTP schemes with S3 labels") {
            val rejected =
                listOf(
                    "http://127.0.0.1:9000",
                    "http://localhost:9000",
                    "http://169.254.169.254",
                    "https://user:pass@s3.us-east-1.amazonaws.com",
                    "https://s3.us-east-1.amazonaws.com?foo=bar",
                    "file:///etc/passwd",
                )
            for (url in rejected) {
                val err = S3EndpointUrlSafety.validateEndpoint(url).shouldBeLeft()
                err.message shouldContain "S3 endpoint URL"
                err.message.lowercase() shouldNotContain "webhook"
            }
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
            val rebindErr =
                S3EndpointUrlSafety
                    .resolveAndValidateEndpointHost("https://evil.example.com", rebindingResolver)
                    .shouldBeLeft()
            rebindErr.message shouldContain "S3 endpoint"
            rebindErr.message.lowercase() shouldNotContain "webhook"

            val lanResolver = DnsResolver { listOf(InetAddress.getByName("10.42.0.15")) }
            S3EndpointUrlSafety
                .resolveAndValidateEndpointHost("http://minio.storage.svc:9000", lanResolver)
                .shouldBeRight()
        }

        test("resolveAndValidateRequestHost validates virtual-hosted bucket subdomain when forcePathStyle is false") {
            val splitDns =
                DnsResolver { host ->
                    when (host) {
                        "s3.attacker.example" -> listOf(InetAddress.getByName("93.184.216.34"))
                        "imds-bucket.s3.attacker.example" -> listOf(InetAddress.getByName("169.254.169.254"))
                        "loopback-bucket.s3.attacker.example" -> listOf(InetAddress.getByName("127.0.0.1"))
                        "safe-bucket.s3.attacker.example" -> listOf(InetAddress.getByName("93.184.216.34"))
                        else -> emptyList()
                    }
                }

            val imdsErr =
                S3EndpointUrlSafety
                    .resolveAndValidateRequestHost(
                        endpoint = "https://s3.attacker.example",
                        bucket = "imds-bucket",
                        forcePathStyle = false,
                        dnsResolver = splitDns,
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            imdsErr.message shouldContain "imds-bucket.s3.attacker.example"
            imdsErr.message.lowercase() shouldNotContain "webhook"

            S3EndpointUrlSafety
                .resolveAndValidateRequestHost(
                    endpoint = "https://s3.attacker.example",
                    bucket = "loopback-bucket",
                    forcePathStyle = false,
                    dnsResolver = splitDns,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            S3EndpointUrlSafety
                .resolveAndValidateRequestHost(
                    endpoint = "https://s3.attacker.example",
                    bucket = "safe-bucket",
                    forcePathStyle = false,
                    dnsResolver = splitDns,
                ).shouldBeRight()

            // Path-style validates bare endpoint host even when the bucket subdomain resolves elsewhere
            S3EndpointUrlSafety
                .resolveAndValidateRequestHost(
                    endpoint = "https://s3.attacker.example",
                    bucket = "imds-bucket",
                    forcePathStyle = true,
                    dnsResolver = splitDns,
                ).shouldBeRight()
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

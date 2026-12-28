package app.hononeko.miru.domain

import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.InetAddress
import java.net.UnknownHostException

class OutboundUrlSafetyTest :
    FunSpec({
        context("IP policy matrix") {
            test("blocks cloud metadata, link-local, unspecified, and multicast ranges across every policy") {
                val alwaysBlocked =
                    listOf(
                        "0.0.0.0",
                        "0.1.2.3",
                        "169.254.169.254",
                        "169.254.170.2",
                        "100.100.100.200",
                        "224.0.0.1",
                        "240.0.0.1",
                        "255.255.255.255",
                        "::",
                        "fe80::1",
                        "fd00:ec2::254",
                        "ff02::1",
                        "64:ff9b::169.254.169.254",
                        "64:ff9b:1::169.254.169.254",
                        "2002:a9fe:a9fe::1",
                    )
                for (policy in OutboundIpPolicy.entries) {
                    for (ip in alwaysBlocked) {
                        OutboundUrlSafety.isAllowedAddress(InetAddress.getByName(ip), policy) shouldBe false
                    }
                }

                // Raw 16-byte IPv4-mapped & IPv4-compatible IPv6 IMDS payloads
                val mappedImds =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        0xFF.toByte(), 0xFF.toByte(),
                        169.toByte(), 254.toByte(), 169.toByte(), 254.toByte(),
                    )
                val compatImds =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        169.toByte(), 254.toByte(), 169.toByte(), 254.toByte(),
                    )
                val mappedAlibabaImds =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        0xFF.toByte(), 0xFF.toByte(),
                        100, 100, 100, 200.toByte(),
                    )
                for (policy in OutboundIpPolicy.entries) {
                    OutboundUrlSafety.isAllowedIpv6(mappedImds, policy) shouldBe false
                    OutboundUrlSafety.isAllowedIpv6(compatImds, policy) shouldBe false
                    OutboundUrlSafety.isAllowedIpv6(mappedAlibabaImds, policy) shouldBe false
                }

                // Teredo (2001:0000::/32) client IPv4 is stored XOR 0xFF in bytes 12..15
                val teredoImds =
                    byteArrayOf(
                        0x20, 0x01, 0x00, 0x00, 0x41, 0x36, 0xE3.toByte(), 0x78,
                        0x80.toByte(), 0x00, 0x63, 0xBF.toByte(),
                        (169 xor 0xFF).toByte(), (254 xor 0xFF).toByte(),
                        (169 xor 0xFF).toByte(), (254 xor 0xFF).toByte(),
                    )
                val teredoLoopback =
                    byteArrayOf(
                        0x20, 0x01, 0x00, 0x00, 0x41, 0x36, 0xE3.toByte(), 0x78,
                        0x80.toByte(), 0x00, 0x63, 0xBF.toByte(),
                        (127 xor 0xFF).toByte(), 0xFF.toByte(), 0xFF.toByte(), (1 xor 0xFF).toByte(),
                    )
                val teredoPublic =
                    byteArrayOf(
                        0x20, 0x01, 0x00, 0x00, 0x41, 0x36, 0xE3.toByte(), 0x78,
                        0x80.toByte(), 0x00, 0x63, 0xBF.toByte(),
                        (1 xor 0xFF).toByte(), (1 xor 0xFF).toByte(),
                        (1 xor 0xFF).toByte(), (1 xor 0xFF).toByte(),
                    )
                for (policy in OutboundIpPolicy.entries) {
                    OutboundUrlSafety.isAllowedIpv6(teredoImds, policy) shouldBe false
                    OutboundUrlSafety.isAllowedIpv6(teredoPublic, policy) shouldBe true
                }
                OutboundUrlSafety.isAllowedIpv6(teredoLoopback, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(teredoLoopback, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(teredoLoopback, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe true

                // IPv4-translated (::ffff:0:0:0/96)
                val translatedImds =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0,
                        0xFF.toByte(), 0xFF.toByte(), 0, 0,
                        169.toByte(), 254.toByte(), 169.toByte(), 254.toByte(),
                    )
                val translatedLoopback =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0,
                        0xFF.toByte(), 0xFF.toByte(), 0, 0,
                        127, 0, 0, 1,
                    )
                val translatedPrivate =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0,
                        0xFF.toByte(), 0xFF.toByte(), 0, 0,
                        10, 0, 0, 5,
                    )
                val translatedPublic =
                    byteArrayOf(
                        0, 0, 0, 0, 0, 0, 0, 0,
                        0xFF.toByte(), 0xFF.toByte(), 0, 0,
                        1, 1, 1, 1,
                    )
                for (policy in OutboundIpPolicy.entries) {
                    OutboundUrlSafety.isAllowedIpv6(translatedImds, policy) shouldBe false
                    OutboundUrlSafety.isAllowedIpv6(translatedPublic, policy) shouldBe true
                }
                OutboundUrlSafety.isAllowedIpv6(translatedLoopback, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(translatedLoopback, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(translatedLoopback, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe true
                OutboundUrlSafety.isAllowedIpv6(translatedPrivate, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(translatedPrivate, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe true
                OutboundUrlSafety.isAllowedIpv6(translatedPrivate, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe true
            }

            test("enforces distinct loopback, RFC 1918, CGNAT, ULA, and NAT64 rules per policy") {
                val loopback = listOf("127.0.0.1", "127.1.2.3", "::1", "64:ff9b::127.0.0.1", "64:ff9b:1::127.0.0.1")
                val privateRanges = listOf("10.0.0.5", "172.16.4.20", "192.168.1.50", "100.64.0.5", "fd00::10")
                val publicRanges = listOf("1.1.1.1", "93.184.216.34", "2606:2800:220:1:248:1893:25c8:1946", "64:ff9b::0101:0101")

                for (ip in loopback) {
                    val addr = InetAddress.getByName(ip)
                    OutboundUrlSafety.isAllowedAddress(addr, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                    OutboundUrlSafety.isAllowedAddress(addr, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe false
                    OutboundUrlSafety.isAllowedAddress(addr, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe true
                }

                // Raw 16-byte ::ffff:127.0.0.1
                val mappedLoopback =
                    byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)
                OutboundUrlSafety.isAllowedIpv6(mappedLoopback, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(mappedLoopback, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(mappedLoopback, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe true

                for (ip in privateRanges) {
                    val addr = InetAddress.getByName(ip)
                    OutboundUrlSafety.isAllowedAddress(addr, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                    OutboundUrlSafety.isAllowedAddress(addr, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe true
                    OutboundUrlSafety.isAllowedAddress(addr, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe true
                }

                // Local-use NAT64 64:ff9b:1::/48 is blocked completely for PUBLIC_ONLY even with a public embedded IPv4
                val localNat64Public = InetAddress.getByName("64:ff9b:1::1.1.1.1")
                OutboundUrlSafety.isAllowedAddress(localNat64Public, OutboundIpPolicy.PUBLIC_ONLY) shouldBe false
                OutboundUrlSafety.isAllowedAddress(localNat64Public, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe true

                for (policy in OutboundIpPolicy.entries) {
                    for (ip in publicRanges) {
                        OutboundUrlSafety.isAllowedAddress(InetAddress.getByName(ip), policy) shouldBe true
                    }
                }

                // Malformed raw byte lengths fail closed
                OutboundUrlSafety.isAllowedIpv4(byteArrayOf(1, 1, 1), OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe false
                OutboundUrlSafety.isAllowedIpv6(byteArrayOf(0, 1), OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe false
            }
        }

        context("hostnames and non-canonical numeric IPv4") {
            test("blocks cloud metadata hostnames under all policies and localhost when loopback is disallowed") {
                val metadataHosts =
                    listOf("metadata.google.internal", "metadata.google.internal.", "METADATA", "metadata.goog", "instance-data")
                for (policy in OutboundIpPolicy.entries) {
                    for (host in metadataHosts) {
                        OutboundUrlSafety.isBlockedHostname(host, policy) shouldBe true
                    }
                }

                OutboundUrlSafety.isBlockedHostname("localhost", OutboundIpPolicy.PUBLIC_ONLY) shouldBe true
                OutboundUrlSafety.isBlockedHostname("sub.localhost.", OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK) shouldBe true
                OutboundUrlSafety.isBlockedHostname("localhost", OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe false
                OutboundUrlSafety.isBlockedHostname("sub.localhost", OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) shouldBe false
            }

            test("detects non-canonical integer, hex, octal, short-form, and out-of-range numeric IPv4 literals") {
                val nonCanonical =
                    listOf(
                        "2130706433",
                        "0x7f000001",
                        "0x7f.0.0.1",
                        "0177.0.0.1",
                        "169.254.43518",
                        "127.1",
                        "999.0.0.1",
                        "01.2.3.4",
                    )
                for (host in nonCanonical) {
                    OutboundUrlSafety.isNonCanonicalNumericIpv4Host(host) shouldBe true
                }

                val allowedHosts =
                    listOf(
                        "192.168.1.50",
                        "0.0.0.0",
                        "127.0.0.1",
                        "[::1]",
                        "idp.example.com",
                        "123.example.com",
                        "",
                    )
                for (host in allowedHosts) {
                    OutboundUrlSafety.isNonCanonicalNumericIpv4Host(host) shouldBe false
                }
            }
        }

        context("validateUrlSyntax and resolveAndValidateHost") {
            test("honors urlLabel, fieldName, query/fragment flag, trailing-slash stripping, and opaque URIs") {
                val err =
                    OutboundUrlSafety
                        .validateUrlSyntax(
                            rawUrl = "http://169.254.169.254/latest/meta-data",
                            policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
                            urlLabel = "custom endpoint URL",
                            fieldName = "customUrl",
                        ).shouldBeLeft()
                err.message shouldContain "Invalid custom endpoint URL:"
                err.fieldErrors.keys shouldContainExactly setOf("customUrl")

                OutboundUrlSafety
                    .validateUrlSyntax(
                        rawUrl = "http:opaque",
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
                        urlLabel = "custom endpoint URL",
                        fieldName = "customUrl",
                    ).shouldBeLeft()

                OutboundUrlSafety
                    .validateUrlSyntax(
                        rawUrl = "https://idp.example.com/auth?prompt=login",
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
                        urlLabel = "OIDC URL",
                        fieldName = "authorization_endpoint",
                        allowQueryAndFragment = true,
                        stripTrailingSlash = false,
                    ).shouldBeRight() shouldBe "https://idp.example.com/auth?prompt=login"

                OutboundUrlSafety
                    .validateUrlSyntax(
                        rawUrl = "https://s3.example.com/",
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                        urlLabel = "S3 endpoint URL",
                        fieldName = "endpoint",
                        allowQueryAndFragment = false,
                        stripTrailingSlash = true,
                    ).shouldBeRight() shouldBe "https://s3.example.com"
            }

            test("maps blank hosts, blocked hosts, DNS errors, empty answers, and mixed IP records cleanly") {
                OutboundUrlSafety
                    .resolveAndValidateHost(
                        host = "   ",
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                        targetLabel = "S3 endpoint",
                        fieldName = "endpoint",
                        provider = "s3",
                        resolveAll = { emptyList() },
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val nxErr =
                    OutboundUrlSafety
                        .resolveAndValidateHost(
                            host = "missing.example.test",
                            policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
                            targetLabel = "OIDC discovery",
                            fieldName = "discovery",
                            provider = "oidc",
                            resolveAll = { throw UnknownHostException("nxdomain") },
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                nxErr.provider shouldBe "oidc"
                nxErr.message shouldContain "OIDC discovery"

                OutboundUrlSafety
                    .resolveAndValidateHost(
                        host = "blocked.example.test",
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                        targetLabel = "S3 endpoint",
                        fieldName = "endpoint",
                        provider = "s3",
                        resolveAll = { throw SecurityException("denied") },
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // Mixed valid + blocked record fails closed
                val mixedErr =
                    OutboundUrlSafety
                        .resolveAndValidateHost(
                            host = "dual.example.test",
                            policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                            targetLabel = "S3 endpoint",
                            fieldName = "endpoint",
                            provider = "s3",
                            resolveAll = {
                                listOf(
                                    InetAddress.getByName("93.184.216.34"),
                                    InetAddress.getByName("127.0.0.1"),
                                )
                            },
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                mixedErr.message shouldContain "S3 endpoint"
            }

            test("isSameOrigin normalizes scheme, case, trailing dot, and default HTTP/HTTPS ports") {
                OutboundUrlSafety.isSameOrigin("https://Jellyfin.Local/web", "https://jellyfin.local:443/System/Info") shouldBe true
                OutboundUrlSafety.isSameOrigin("http://192.168.1.50:80/a", "http://192.168.1.50/b") shouldBe true
                OutboundUrlSafety.isSameOrigin("https://example.com./a", "https://example.com/b") shouldBe true
                OutboundUrlSafety.isSameOrigin("http://[::1]:8096/a", "http://[::1]:8096/b") shouldBe true

                OutboundUrlSafety.isSameOrigin("http://192.168.1.50:8080/a", "http://192.168.1.50:8081/a") shouldBe false
                OutboundUrlSafety.isSameOrigin("http://192.168.1.50/a", "https://192.168.1.50/a") shouldBe false
                OutboundUrlSafety.isSameOrigin("http://192.168.1.50:8080/a", "http://192.168.1.99:8080/a") shouldBe false
                OutboundUrlSafety.isSameOrigin("ftp://192.168.1.50/a", "ftp://192.168.1.50/b") shouldBe false
                OutboundUrlSafety.isSameOrigin("not a url", "http://192.168.1.50/a") shouldBe false
                OutboundUrlSafety.isSameOrigin("http://192.168.1.50/a", "not a url") shouldBe false
                OutboundUrlSafety.isSameOrigin("http:///no-host", "http:///no-host") shouldBe false
            }
        }
    })

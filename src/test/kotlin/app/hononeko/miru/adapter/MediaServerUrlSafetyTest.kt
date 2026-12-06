package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.net.InetAddress
import java.net.UnknownHostException

class MediaServerUrlSafetyTest :
    FunSpec({
        test("accepts LAN, Tailscale, ULA IPv6, public, and loopback media server URLs") {
            val allowed =
                listOf(
                    "http://192.168.1.50:32400/",
                    "http://10.0.0.15:8096",
                    "http://172.16.0.10:32400",
                    "http://100.64.0.5:8096",
                    "http://127.0.0.1:32400",
                    "http://[::1]:8096",
                    "http://[fd00::10]:8096",
                    "https://media.example.com:443",
                )
            val dns = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) }
            for (url in allowed) {
                MediaServerUrlSafety.validateAndResolveBaseUrl(url, dnsResolver = dns).shouldBeRight() shouldBe url.trimEnd('/')
            }
        }

        test("rejects cloud metadata, link-local, unspecified, multicast, non-canonical numeric IPs, and invalid syntax") {
            val rejected =
                listOf(
                    "",
                    "ftp://192.168.1.50:32400",
                    "http://user:pass@192.168.1.50:32400",
                    "http://192.168.1.50:32400?foo=bar",
                    "http://192.168.1.50:32400#frag",
                    "http://169.254.169.254/latest/meta-data",
                    "http://100.100.100.200/latest/meta-data",
                    "http://[fd00:ec2::254]/latest/meta-data",
                    "http://[fe80::1]:8096",
                    "http://0.0.0.0:32400",
                    "http://[::]:32400",
                    "http://224.0.0.1:32400",
                    "http://[ff02::1]:32400",
                    "http://[::ffff:169.254.169.254]",
                    "http://[64:ff9b:1::169.254.169.254]",
                    "http://metadata.google.internal",
                    "http://2130706433:32400",
                    "http://0x7f000001:32400",
                    "http://0177.0.0.1:32400",
                    "http://169.254.43518",
                )
            for (url in rejected) {
                MediaServerUrlSafety.validateBaseUrlSyntax(url).shouldBeLeft()
            }
        }

        test("rejects DNS rebinding to metadata/blocked ranges and maps DNS failures to typed errors") {
            val blockedIps =
                listOf(
                    "169.254.169.254",
                    "100.100.100.200",
                    "fd00:ec2::254",
                    "fe80::1",
                    "0.0.0.0",
                    "::",
                    "224.0.0.1",
                    "ff02::1",
                    "::ffff:169.254.169.254",
                    "64:ff9b::169.254.169.254",
                    "64:ff9b:1::169.254.169.254",
                    "2002:a9fe:a9fe::1",
                )
            for (ip in blockedIps) {
                MediaServerUrlSafety
                    .resolveAndValidateHost("rebind.local", dnsResolver = DnsResolver { listOf(InetAddress.getByName(ip)) })
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }

            MediaServerUrlSafety
                .resolveAndValidateHost("missing.invalid", dnsResolver = DnsResolver { throw UnknownHostException("nxdomain") })
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            MediaServerUrlSafety
                .resolveAndValidateHost("empty.invalid", dnsResolver = DnsResolver { emptyList() })
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            MediaServerUrlSafety
                .resolveAndValidateHost("denied.invalid", dnsResolver = DnsResolver { throw SecurityException("denied") })
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("Plex and Jellyfin HTTP clients do not follow 3xx redirects") {
            var requestCount = 0
            val engine =
                MockEngine {
                    requestCount++
                    respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data/"),
                    )
                }
            createPlexHttpClient(engine = engine).use { plexClient ->
                plexClient.get("http://192.168.1.50:32400/").status shouldBe HttpStatusCode.Found
            }
            createJellyfinHttpClient(engine = engine).use { jfClient ->
                jfClient.get("http://192.168.1.75:8096/System/Info").status shouldBe HttpStatusCode.Found
            }
            requestCount shouldBe 2
        }
    })

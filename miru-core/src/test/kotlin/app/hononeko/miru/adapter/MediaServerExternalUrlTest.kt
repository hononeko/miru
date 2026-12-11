package app.hononeko.miru.adapter

import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class MediaServerExternalUrlTest :
    FunSpec({
        fun server(
            serverType: String = "plex",
            machineId: String = "mach-1",
            externalUrl: String? = null,
        ): MediaServerRecord =
            MediaServerRecord(
                id = "srv-1",
                name = "Media",
                serverType = serverType,
                machineId = machineId,
                baseUrl = "http://internal:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                externalUrl = externalUrl,
            )

        test("validate clears null or blank values") {
            MediaServerExternalUrl.validate(null).shouldBeRight().shouldBeNull()
            MediaServerExternalUrl.validate("").shouldBeRight().shouldBeNull()
            MediaServerExternalUrl.validate("   \t\n  ").shouldBeRight().shouldBeNull()
        }

        test("validate trims, strips trailing slashes, and preserves reverse-proxy path prefixes") {
            MediaServerExternalUrl.validate("  https://media.example.com/  ")
                .shouldBeRight() shouldBe "https://media.example.com"
            MediaServerExternalUrl.validate("https://media.example.com/jellyfin/")
                .shouldBeRight() shouldBe "https://media.example.com/jellyfin"
            MediaServerExternalUrl.validate("https://media.example.com/plex///")
                .shouldBeRight() shouldBe "https://media.example.com/plex"
            MediaServerExternalUrl.validate("http://192.168.1.50:8096/")
                .shouldBeRight() shouldBe "http://192.168.1.50:8096"
            MediaServerExternalUrl.validate("https://[::1]:8443/media/")
                .shouldBeRight() shouldBe "https://[::1]:8443/media"

            val maxPrefix = "https://example.com/"
            val exactMax = maxPrefix + "a".repeat(MediaServerExternalUrl.MAX_LENGTH - maxPrefix.length)
            MediaServerExternalUrl.validate(exactMax).shouldBeRight() shouldBe exactMax
        }

        test("validate rejects invalid schemes, missing hosts, credentials, queries, fragments, whitespace, controls, and oversize URLs") {
            val invalidInputs =
                listOf(
                    "ftp://media.example.com",
                    "javascript:alert(1)",
                    "file:///etc/passwd",
                    "media.example.com:8096",
                    "https://",
                    "https:///",
                    "https://foo_bar.local",
                    "https://user:pass@media.example.com",
                    "https://user@media.example.com",
                    "https://@media.example.com",
                    "https://media.example.com?token=1",
                    "https://media.example.com/?",
                    "https://media.example.com#section",
                    "https://media.example.com/#",
                    "https://media.example.com/my server",
                    "https://media.example.com/\u00A0path",
                    "https://media.example.com/\u0000",
                    "https://media.example.com/\u0007",
                    "https://example.com/" + "a".repeat(MediaServerExternalUrl.MAX_LENGTH),
                )
            for (raw in invalidInputs) {
                val err = MediaServerExternalUrl.validate(raw).shouldBeLeft()
                err.fieldErrors shouldContainKey "externalUrl"
            }
        }

        fun stubProvider(
            serverType: String = "custom",
            supportsDeepLinks: Boolean = true,
            urlBuilder: (externalUrl: String, machineId: String, ratingKey: String) -> String? = { ext, mid, rk ->
                "$ext/items/${MediaServerExternalUrl.encodeComponent(rk)}?server=${MediaServerExternalUrl.encodeComponent(mid)}"
            },
        ): MediaServerProvider =
            object : MediaServerProvider {
                override val serverType: String = serverType
                override val displayName: String = serverType.replaceFirstChar(Char::uppercase)
                override val capabilities: MediaServerCapabilities =
                    MediaServerCapabilities(supportsDeepLinks = supportsDeepLinks)

                override fun buildMediaItemUrl(
                    externalUrl: String,
                    machineId: String,
                    ratingKey: String,
                ): String? = urlBuilder(externalUrl, machineId, ratingKey)

                override fun openConnection(
                    config: ServerInstanceConnectionConfig,
                    pipelineScope: kotlinx.coroutines.CoroutineScope,
                ): OpenedServerConnection = error("unused in unit test")
            }

        test("buildMediaItemUrl delegates normalized externalUrl and trimmed ratingKey to MediaServerProvider") {
            val provider = stubProvider()
            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "custom", machineId = "mach 1", externalUrl = "  https://media.example.com/sub/  "),
                ratingKey = " item:42 ",
                provider = provider,
            ) shouldBe "https://media.example.com/sub/items/item%3A42?server=mach%201"
        }

        test("buildMediaItemUrl returns null when provider disables supportsDeepLinks or returns null") {
            val disabledProvider = stubProvider(supportsDeepLinks = false)
            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(externalUrl = "https://media.example.com"),
                ratingKey = "12345",
                provider = disabledProvider,
            ).shouldBeNull()

            val nullBuilderProvider = stubProvider(urlBuilder = { _, _, _ -> null })
            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(externalUrl = "https://media.example.com"),
                ratingKey = "12345",
                provider = nullBuilderProvider,
            ).shouldBeNull()
        }

        test("buildMediaItemUrl returns null when server, externalUrl, ratingKey, or provider is missing or invalid") {
            val provider = stubProvider()
            MediaServerExternalUrl.buildMediaItemUrl(null, "12345", provider).shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = null), "12345", provider).shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "  "), "12345", provider).shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "javascript:alert(1)"), "12345", provider).shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "https://plex.example.com"), "  ", provider).shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "https://plex.example.com"), "12345", null).shouldBeNull()
        }
    })

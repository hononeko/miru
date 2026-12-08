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

        test("buildMediaItemUrl builds Jellyfin item URLs with optional path prefix and machineId") {
            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "jellyfin", machineId = "jf-mach-1", externalUrl = "https://media.example.com/jellyfin"),
                ratingKey = "item 1",
            ) shouldBe "https://media.example.com/jellyfin/web/#/details?id=item%201&serverId=jf-mach-1"

            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "JELLYFIN", machineId = "   ", externalUrl = "https://jf.example.com/"),
                ratingKey = "abc123",
            ) shouldBe "https://jf.example.com/web/#/details?id=abc123"
        }

        test("buildMediaItemUrl builds Plex item URLs for self-hosted and app.plex.tv") {
            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "plex", machineId = "mach-plex-1", externalUrl = "https://plex.example.com/"),
                ratingKey = "12345",
            ) shouldBe "https://plex.example.com/web/index.html#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "plex", machineId = "mach-plex-1", externalUrl = "https://plex.example.com/plex"),
                ratingKey = "12345",
            ) shouldBe "https://plex.example.com/plex/web/index.html#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "PLEX", machineId = "mach-plex-1", externalUrl = "https://APP.PLEX.TV"),
                ratingKey = "12345",
            ) shouldBe "https://app.plex.tv/desktop/#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"
        }

        test("buildMediaItemUrl builds Silo item URLs with optional path prefix") {
            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "silo", machineId = "silo-mach-1", externalUrl = "https://silo.example.com/"),
                ratingKey = "movie-tmdb-438631",
            ) shouldBe "https://silo.example.com/item/movie-tmdb-438631"

            MediaServerExternalUrl.buildMediaItemUrl(
                server = server(serverType = "SILO", machineId = "silo-mach-1", externalUrl = "https://media.example.com/silo"),
                ratingKey = "movie:heat 1995",
            ) shouldBe "https://media.example.com/silo/item/movie%3Aheat%201995"
        }

        test("buildMediaItemUrl returns null when server, externalUrl, ratingKey, plex machineId, or serverType is missing/unsupported") {
            MediaServerExternalUrl.buildMediaItemUrl(null, "12345").shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = null), "12345").shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "  "), "12345").shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "javascript:alert(1)"), "12345").shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(server(externalUrl = "https://plex.example.com"), "  ").shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(
                server(serverType = "plex", machineId = " ", externalUrl = "https://plex.example.com"),
                "12345",
            ).shouldBeNull()
            MediaServerExternalUrl.buildMediaItemUrl(
                server(serverType = "emby", machineId = "m-1", externalUrl = "https://emby.example.com"),
                "12345",
            ).shouldBeNull()
        }
    })

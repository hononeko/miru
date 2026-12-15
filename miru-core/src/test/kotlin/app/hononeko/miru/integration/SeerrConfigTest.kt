package app.hononeko.miru.integration

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SeerrConfigTest :
    FunSpec({
        context("SeerrConfigJson") {
            test("returns defaults for blank or malformed config JSON") {
                SeerrConfigJson.parse(null) shouldBe SeerrConfigSettings()
                SeerrConfigJson.parse("   ") shouldBe SeerrConfigSettings()
                SeerrConfigJson.parse("not-json") shouldBe SeerrConfigSettings()
                SeerrConfigJson.parse("[]") shouldBe SeerrConfigSettings()
                SeerrConfigJson.parse("{}") shouldBe SeerrConfigSettings()
            }

            test("parses valid externalUrl and showExternalUrlToViewers, stripping trailing slash") {
                val parsed =
                    SeerrConfigJson.parse(
                        """{"externalUrl":"https://requests.example.com/","showExternalUrlToViewers":true}""",
                    )
                parsed shouldBe
                    SeerrConfigSettings(
                        externalUrl = "https://requests.example.com",
                        showExternalUrlToViewers = true,
                    )
            }

            test("forces showExternalUrlToViewers false when externalUrl is missing or invalid") {
                SeerrConfigJson.parse("""{"showExternalUrlToViewers":true}""") shouldBe
                    SeerrConfigSettings(externalUrl = null, showExternalUrlToViewers = false)

                SeerrConfigJson.parse("""{"externalUrl":"javascript:alert(1)","showExternalUrlToViewers":true}""") shouldBe
                    SeerrConfigSettings(externalUrl = null, showExternalUrlToViewers = false)

                SeerrConfigJson.parse("""{"externalUrl":"https://user:pass@seerr.example.com","showExternalUrlToViewers":true}""") shouldBe
                    SeerrConfigSettings(externalUrl = null, showExternalUrlToViewers = false)
            }

            test("mergeInto writes normalized fields, preserves unrelated keys, and clears both when externalUrl is null") {
                val initial = """{"customFlag":42,"externalUrl":"https://old.example.com","showExternalUrlToViewers":true}"""
                val updated =
                    SeerrConfigJson.mergeInto(
                        existingConfigJson = initial,
                        settings =
                            SeerrConfigSettings(
                                externalUrl = "https://seerr.example.com/",
                                showExternalUrlToViewers = false,
                            ),
                    )
                updated shouldBe """{"customFlag":42,"externalUrl":"https://seerr.example.com","showExternalUrlToViewers":false}"""
                SeerrConfigJson.parse(updated) shouldBe
                    SeerrConfigSettings(externalUrl = "https://seerr.example.com", showExternalUrlToViewers = false)

                val cleared =
                    SeerrConfigJson.mergeInto(
                        existingConfigJson = updated,
                        settings = SeerrConfigSettings(externalUrl = null, showExternalUrlToViewers = true),
                    )
                cleared shouldBe """{"customFlag":42}"""
                SeerrConfigJson.parse(cleared) shouldBe
                    SeerrConfigSettings(externalUrl = null, showExternalUrlToViewers = false)
            }
        }

        context("SeerrDeepLinkUrl") {
            test("builds movie and tv deep-link URLs and strips trailing slashes") {
                SeerrDeepLinkUrl.buildTitleUrl(
                    externalUrl = "https://seerr.example.com/",
                    mediaType = ExternalMediaType.MOVIE,
                    tmdbId = 550L,
                ) shouldBe "https://seerr.example.com/movie/550"

                SeerrDeepLinkUrl.buildTitleUrl(
                    externalUrl = "http://requests.lan:5055/seerr/",
                    mediaType = ExternalMediaType.TV,
                    tmdbId = 1396L,
                ) shouldBe "http://requests.lan:5055/seerr/tv/1396"
            }

            test("returns null when externalUrl or tmdbId is missing or invalid") {
                SeerrDeepLinkUrl.buildTitleUrl(null, ExternalMediaType.MOVIE, 550L) shouldBe null
                SeerrDeepLinkUrl.buildTitleUrl("   ", ExternalMediaType.MOVIE, 550L) shouldBe null
                SeerrDeepLinkUrl.buildTitleUrl("ftp://seerr.example.com", ExternalMediaType.MOVIE, 550L) shouldBe null
                SeerrDeepLinkUrl.buildTitleUrl("https://seerr.example.com?x=1", ExternalMediaType.MOVIE, 550L) shouldBe null
                SeerrDeepLinkUrl.buildTitleUrl("https://seerr.example.com", ExternalMediaType.MOVIE, null) shouldBe null
                SeerrDeepLinkUrl.buildTitleUrl("https://seerr.example.com", ExternalMediaType.MOVIE, 0L) shouldBe null
                SeerrDeepLinkUrl.buildTitleUrl("https://seerr.example.com", ExternalMediaType.TV, -7L) shouldBe null
            }

            test("extracts numeric TMDB IDs from canonical and legacy GUIDs") {
                SeerrDeepLinkUrl.extractTmdbIdFromGuid("tmdb://693134") shouldBe 693134L
                SeerrDeepLinkUrl.extractTmdbIdFromGuid("com.plexapp.agents.themoviedb://1396/1/2") shouldBe 1396L
                SeerrDeepLinkUrl.extractTmdbIdFromGuid("tvdb://81189") shouldBe null
                SeerrDeepLinkUrl.extractTmdbIdFromGuid("imdb://tt0903747") shouldBe null
                SeerrDeepLinkUrl.extractTmdbIdFromGuid("tmdb://not-a-number") shouldBe null
                SeerrDeepLinkUrl.extractTmdbIdFromGuid("tmdb://0") shouldBe null
                SeerrDeepLinkUrl.extractTmdbIdFromGuid(null) shouldBe null

                SeerrDeepLinkUrl.extractTmdbId(listOf("imdb://tt0903747", "tvdb://81189", "tmdb://1396")) shouldBe 1396L
                SeerrDeepLinkUrl.extractTmdbId(listOf("imdb://tt0903747", "tvdb://81189")) shouldBe null
            }
        }
    })

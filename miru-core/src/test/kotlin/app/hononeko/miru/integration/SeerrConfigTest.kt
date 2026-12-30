package app.hononeko.miru.integration

import app.hononeko.miru.config.MiruFeature
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SeerrConfigTest :
    FunSpec({
        context("SeerrConfigSpec") {
            test("declares Seerr metadata, allowlisted config keys, and normalizes valid config objects") {
                SeerrConfigSpec.type shouldBe IntegrationType.SEERR
                SeerrConfigSpec.requiredFeature shouldBe MiruFeature.SEERR_INTEGRATION
                SeerrConfigSpec.secretFieldName shouldBe "apiKey"
                SeerrConfigSpec.secretDisplayName shouldBe "Seerr API key"
                SeerrConfigSpec.allowedConfigKeys shouldBe
                    setOf("externalUrl", "showExternalUrlToViewers", "requestsEnabled", "issuesEnabled", "allowTriage")

                val normalized =
                    SeerrConfigSpec
                        .validateConfigObject(
                            JsonObject(
                                mapOf(
                                    "externalUrl" to JsonPrimitive("https://requests.example.com/"),
                                    "showExternalUrlToViewers" to JsonPrimitive(true),
                                ),
                            ),
                        ).shouldBeRight()
                normalized.toString() shouldBe
                    """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":true}"""

                // Null / absent externalUrl clears both fields
                val cleared =
                    SeerrConfigSpec
                        .validateConfigObject(
                            JsonObject(
                                mapOf(
                                    "externalUrl" to JsonNull,
                                    "showExternalUrlToViewers" to JsonPrimitive(true),
                                ),
                            ),
                        ).shouldBeRight()
                cleared.toString() shouldBe "{}"
            }

            test("rejects malformed externalUrl or non-boolean showExternalUrlToViewers values") {
                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("externalUrl" to JsonPrimitive(123))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "externalUrl"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("externalUrl" to JsonArray(emptyList()))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "externalUrl"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("externalUrl" to JsonPrimitive("ftp://bad.example.com"))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "externalUrl"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("showExternalUrlToViewers" to JsonPrimitive("true"))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "showExternalUrlToViewers"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("showExternalUrlToViewers" to JsonPrimitive(1))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "showExternalUrlToViewers"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("showExternalUrlToViewers" to JsonObject(emptyMap()))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "showExternalUrlToViewers"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("allowTriage" to JsonPrimitive("false"))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "allowTriage"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("requestsEnabled" to JsonPrimitive("false"))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "requestsEnabled"

                SeerrConfigSpec
                    .validateConfigObject(JsonObject(mapOf("issuesEnabled" to JsonPrimitive(0))))
                    .shouldBeLeft()
                    .fieldErrors shouldContainKey "issuesEnabled"

                // Legacy allowTriage is accepted on input but omitted from persisted JSON
                val legacyTriage =
                    SeerrConfigSpec
                        .validateConfigObject(
                            JsonObject(
                                mapOf(
                                    "allowTriage" to JsonPrimitive(false),
                                    "requestsEnabled" to JsonPrimitive(false),
                                    "issuesEnabled" to JsonPrimitive(true),
                                ),
                            ),
                        ).shouldBeRight()
                legacyTriage.toString() shouldBe """{"requestsEnabled":false}"""
            }
        }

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

            test("serialize writes strictly normalized allowlisted fields and clears both when externalUrl is null") {
                val serialized =
                    SeerrConfigJson.serialize(
                        SeerrConfigSettings(
                            externalUrl = "https://seerr.example.com/",
                            showExternalUrlToViewers = false,
                        ),
                    )
                serialized shouldBe """{"externalUrl":"https://seerr.example.com","showExternalUrlToViewers":false}"""
                SeerrConfigJson.parse(serialized) shouldBe
                    SeerrConfigSettings(externalUrl = "https://seerr.example.com", showExternalUrlToViewers = false)

                val cleared =
                    SeerrConfigJson.serialize(
                        SeerrConfigSettings(externalUrl = null, showExternalUrlToViewers = true),
                    )
                cleared shouldBe "{}"
                SeerrConfigJson.parse(cleared) shouldBe
                    SeerrConfigSettings(
                        externalUrl = null,
                        showExternalUrlToViewers = false,
                        requestsEnabled = true,
                        issuesEnabled = true,
                    )

                val featuresOff =
                    SeerrConfigJson.serialize(
                        SeerrConfigSettings(
                            externalUrl = null,
                            showExternalUrlToViewers = false,
                            requestsEnabled = false,
                            issuesEnabled = false,
                        ),
                    )
                featuresOff shouldBe """{"requestsEnabled":false,"issuesEnabled":false}"""
                val parsedOff = SeerrConfigJson.parse(featuresOff)
                parsedOff shouldBe
                    SeerrConfigSettings(
                        externalUrl = null,
                        showExternalUrlToViewers = false,
                        requestsEnabled = false,
                        issuesEnabled = false,
                    )
                parsedOff.anyFeatureEnabled shouldBe false

                // Legacy paused record (enabled = false with neither feature flag in JSON) stays paused
                SeerrConfigJson.parse("{}", recordEnabled = false) shouldBe
                    SeerrConfigSettings(requestsEnabled = false, issuesEnabled = false)
                SeerrConfigJson.parse(null, recordEnabled = false) shouldBe
                    SeerrConfigSettings(requestsEnabled = false, issuesEnabled = false)
                // Explicit feature flag overrides recordEnabled fallback
                SeerrConfigJson.parse("""{"requestsEnabled":true,"issuesEnabled":false}""", recordEnabled = false) shouldBe
                    SeerrConfigSettings(requestsEnabled = true, issuesEnabled = false)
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

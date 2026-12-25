package app.hononeko.miru.adapter

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.adapter.jellyfin.JellyfinBaseItemDto
import app.hononeko.miru.adapter.jellyfin.JellyfinMapper
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.JellyfinSessionDto
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.plex.PlexGuidDto
import app.hononeko.miru.adapter.plex.PlexMapper
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.PlexMetadataDto
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf

class MediaProviderGuidAndAdapterTest :
    FunSpec({
        test("MediaProviderGuid normalizes direct and legacy Plex schemes and enforces priority") {
            MediaProviderGuid.normalize("tmdb://27205") shouldBe "tmdb://27205"
            MediaProviderGuid.normalize("TVDB://81189/") shouldBe "tvdb://81189"
            MediaProviderGuid.normalize("imdb://TT1375666?lang=en") shouldBe "imdb://tt1375666"
            MediaProviderGuid.normalize("mbid://5b11f4ce-a62d-471e-81fc-a69a8278c7da") shouldBe
                "mbid://5b11f4ce-a62d-471e-81fc-a69a8278c7da"
            MediaProviderGuid.normalize("com.plexapp.agents.themoviedb://603?lang=en") shouldBe "tmdb://603"
            MediaProviderGuid.normalize("com.plexapp.agents.thetvdb://81189/1/2?lang=en") shouldBe "tvdb://81189/1/2"
            MediaProviderGuid.normalize("com.plexapp.agents.imdb://tt0133093?lang=en") shouldBe "imdb://tt0133093"
            MediaProviderGuid.normalize("com.plexapp.agents.musicbrainz://abc-123#frag") shouldBe "mbid://abc-123"

            // Unsupported, malformed, or blank values are ignored
            MediaProviderGuid.normalize(null).shouldBeNull()
            MediaProviderGuid.normalize("   ").shouldBeNull()
            MediaProviderGuid.normalize("plex://movie/5d77682").shouldBeNull()
            MediaProviderGuid.normalize("local://123").shouldBeNull()
            MediaProviderGuid.normalize("imdb://12345").shouldBeNull()
            MediaProviderGuid.normalize("tmdb://bad id").shouldBeNull()
            MediaProviderGuid.normalize("tmdb://${"1".repeat(200)}").shouldBeNull()

            val ordered =
                MediaProviderGuid.normalizeAll(
                    listOf(
                        "mbid://z-1",
                        "imdb://tt1375666",
                        "tvdb://81189",
                        "tmdb://27205",
                        "tmdb://27205",
                        "plex://movie/ignored",
                    ),
                )
            ordered shouldContainExactly listOf("tmdb://27205", "tvdb://81189", "imdb://tt1375666", "mbid://z-1")
            MediaProviderGuid.selectPrimary(ordered) shouldBe "tmdb://27205"

            MediaProviderGuid.extractShowGuid("com.plexapp.agents.thetvdb://81189?lang=en") shouldBe "tvdb://81189"
            MediaProviderGuid.extractShowGuid(null, "com.plexapp.agents.thetvdb://81189/1/2?lang=en") shouldBe "tvdb://81189"
            MediaProviderGuid.extractShowGuid("plex://show/opaque", "tmdb://12345").shouldBeNull()
        }

        test("MediaProviderGuid extracts Jellyfin ProviderIds and foldTitleForGraph folds Unicode deterministically") {
            val jfGuids =
                MediaProviderGuid.fromJellyfinProviderIds(
                    mapOf(
                        "Imdb" to "TT0211915",
                        "Tmdb" to "194",
                        "Tvdb" to " ",
                        "MusicBrainzTrack" to "track-mbid-1",
                        "Unknown" to "ignored",
                    ),
                )
            jfGuids shouldContainExactly listOf("tmdb://194", "imdb://tt0211915", "mbid://track-mbid-1")
            MediaProviderGuid.selectPrimary(jfGuids) shouldBe "tmdb://194"

            foldTitleForGraph("  Pokémon  ") shouldBe "pokemon"
            foldTitleForGraph("POKÉMON") shouldBe "pokemon"
            foldTitleForGraph("Amélie") shouldBe "amelie"
            foldTitleForGraph("Über Show") shouldBe "uber show"
            foldTitleForGraph("Björk") shouldBe "bjork"
            foldTitleForGraph("Jóga") shouldBe "joga"
            foldTitleForGraph("進撃の巨人") shouldBe "進撃の巨人"
            foldTitleForGraph("Кино") shouldBe "кино"
            foldTitleForGraph("   ") shouldBe ""
        }

        test("PlexMapper and PlexMediaServerAdapter capture external GUIDs and send includeGuids=1") {
            val movieMeta =
                PlexMetadataDto().apply {
                    ratingKey = "101"
                    type = "movie"
                    title = "Amélie"
                    year = 2001
                    guid = "plex://movie/5d776825"
                    guids = listOf(PlexGuidDto("imdb://tt0211915"), PlexGuidDto("tmdb://194"))
                }
            val mappedItem = PlexMapper.mapLibraryItem("1", movieMeta)
            mappedItem.providerGuid shouldBe "tmdb://194"
            mappedItem.externalGuids shouldContainExactly listOf("tmdb://194", "imdb://tt0211915")
            mappedItem.grandparentProviderGuid.shouldBeNull()

            val epMeta =
                PlexMetadataDto().apply {
                    ratingKey = "202"
                    type = "episode"
                    title = "Pilot"
                    grandparentTitle = "Breaking Bad"
                    grandparentRatingKey = "200"
                    guid = "com.plexapp.agents.thetvdb://81189/1/1?lang=en"
                    grandparentGuid = "com.plexapp.agents.thetvdb://81189?lang=en"
                    guids = listOf(PlexGuidDto("tvdb://349232"), PlexGuidDto("tmdb://62085"))
                }
            val mappedSession = PlexMapper.mapSession(epMeta)
            mappedSession.media.providerGuid shouldBe "tmdb://62085"
            mappedSession.media.grandparentProviderGuid shouldBe "tvdb://81189"

            var seenIncludeGuids: String? = null
            val engine =
                MockEngine { request ->
                    seenIncludeGuids = request.url.parameters["includeGuids"]
                    respond(
                        content =
                            """
                            {
                              "MediaContainer": {
                                "totalSize": 1,
                                "offset": 0,
                                "Metadata": [
                                  {
                                    "ratingKey": "101",
                                    "type": "movie",
                                    "title": "Inception",
                                    "year": 2010,
                                    "Guid": [{"id": "imdb://tt1375666"}, {"id": "tmdb://27205"}]
                                  }
                                ]
                              }
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val client = createPlexHttpClient(engine = engine)
            try {
                val adapter =
                    PlexMediaServerAdapter(
                        config = PlexConfig(baseUrl = "http://plex.local:32400", token = "secret"),
                        httpClient = client,
                    )
                val page = adapter.fetchLibraryItems("1", start = 0, size = 50, itemType = LibraryItemType.MOVIE).shouldBeRight()
                seenIncludeGuids shouldBe "1"
                page.items.single().providerGuid shouldBe "tmdb://27205"
                page.items.single().externalGuids shouldContainExactly listOf("tmdb://27205", "imdb://tt1375666")
            } finally {
                client.close()
            }
        }

        test("JellyfinMapper and JellyfinMediaServerAdapter capture ProviderIds on library sync and sessions") {
            val itemDto =
                JellyfinBaseItemDto(
                    id = "jf-1",
                    name = "Dune",
                    type = "Movie",
                    productionYear = 2021,
                    providerIds = mapOf("Tmdb" to "438631", "Imdb" to "tt1160419"),
                )
            val libItem = JellyfinMapper.mapLibraryItem("sec-1", itemDto)
            libItem.providerGuid shouldBe "tmdb://438631"
            libItem.externalGuids shouldContainExactly listOf("tmdb://438631", "imdb://tt1160419")

            val session =
                JellyfinMapper.mapSession(
                    JellyfinSessionDto(id = "sess-1", userId = "u-1", userName = "alice"),
                    itemDto,
                )
            session.media.providerGuid shouldBe "tmdb://438631"
            session.media.externalGuids shouldContainExactly listOf("tmdb://438631", "imdb://tt1160419")

            var seenFields: String? = null
            val engine =
                MockEngine { request ->
                    seenFields = request.url.parameters["Fields"]
                    respond(
                        content =
                            """
                            {
                              "Items": [
                                {
                                  "Id": "jf-1",
                                  "Name": "Dune",
                                  "Type": "Movie",
                                  "ProductionYear": 2021,
                                  "ProviderIds": {"Tmdb": "438631", "Imdb": "tt1160419"}
                                }
                              ],
                              "TotalRecordCount": 1,
                              "StartIndex": 0
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val client = createJellyfinHttpClient(engine = engine)
            try {
                val adapter =
                    JellyfinMediaServerAdapter(
                        config = JellyfinConfig(baseUrl = "http://jf.local:8096", apiKey = "secret"),
                        httpClient = client,
                    )
                val page = adapter.fetchLibraryItems("sec-1", start = 0, size = 50, itemType = LibraryItemType.MOVIE).shouldBeRight()
                seenFields.orEmpty() shouldContain "ProviderIds"
                page.items.single().providerGuid shouldBe "tmdb://438631"
            } finally {
                client.close()
            }
        }
    })

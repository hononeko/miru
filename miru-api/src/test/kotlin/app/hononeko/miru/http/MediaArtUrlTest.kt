package app.hononeko.miru.http

import app.hononeko.miru.domain.deriveSiloSeriesId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class MediaArtUrlTest :
    FunSpec({
        test("uses the rating key named in a library art path and derives a stable version hash for revision segments") {
            val v10 = shortArtworkVersionHash("1700000010")
            buildArtUrl("54321", "/library/metadata/54000/art/1700000010") shouldBe "/api/v1/media/54000/art?v=$v10"
            buildArtUrl("54321", "/library/metadata/54000/art/upload?X-Plex-Token=secret") shouldBe "/api/v1/media/54000/art"
            buildArtUrl("12345", "/library/metadata/12345/art") shouldBe "/api/v1/media/12345/art"
        }

        test("uses the rating key named in a library thumb path and derives version hashes for Plex and Jellyfin") {
            val v200 = shortArtworkVersionHash("1700000200")
            buildThumbUrl("77001", "/library/metadata/77000/thumb/1700000200") shouldBe "/api/v1/media/77000/thumb?v=$v200"
            buildThumbUrl("77001", "/library/metadata/77000/thumb/1700000200", serverId = "srv-1") shouldBe
                "/api/v1/media/77000/thumb?serverId=srv-1&v=$v200"
            buildThumbUrl("77001", "/library/metadata/77000/thumb/upload?X-Plex-Token=secret") shouldBe "/api/v1/media/77000/thumb"
            buildThumbUrl("12345", "/library/metadata/12345/thumb") shouldBe "/api/v1/media/12345/thumb"
            // A mismatched kind path falls back to the item's own rating key without inheriting the mismatched revision.
            buildThumbUrl("77001", "/library/metadata/77000/art/1700000200") shouldBe "/api/v1/media/77001/thumb"

            // Jellyfin ?tag= query revisions
            val jfTag = shortArtworkVersionHash("jfTag987")
            buildThumbUrl("ep-1", "/Items/series-9/Images/Primary?tag=jfTag987", serverId = "srv-jf") shouldBe
                "/api/v1/media/series-9/thumb?serverId=srv-jf&v=$jfTag"
            buildArtUrl("ep-1", "/Items/series-9/Images/Backdrop?tag=jfTag987") shouldBe
                "/api/v1/media/series-9/art?v=$jfTag"
            buildThumbUrl("ep-1", "/Items/series-9/Images/Primary") shouldBe "/api/v1/media/series-9/thumb"

            // Silo /api/v2/item-posters/<id> parent deduplication without hashing rotating exp/sig params
            buildThumbUrl(
                "ep-42",
                "/api/v2/item-posters/series-9?exp=1700000000&sig=rotating",
                serverId = "srv-silo",
            ) shouldBe "/api/v1/media/series-9/thumb?serverId=srv-silo"
            val siloRev = shortArtworkVersionHash("rev-4")
            buildThumbUrl(
                "ep-42",
                "/api/v2/item-posters/series-9?v=rev-4&exp=1700&sig=abc",
            ) shouldBe "/api/v1/media/series-9/thumb?v=$siloRev"
            buildArtUrl("ep-42", "/api/v2/item-posters/series-9?kind=backdrop") shouldBe
                "/api/v1/media/series-9/art"
            // Mismatched kind (poster path requested as backdrop) falls back to item's own key
            buildArtUrl("ep-42", "/api/v2/item-posters/series-9?exp=1700&sig=abc") shouldBe
                "/api/v1/media/ep-42/art"

            // Silo cached /api/v2/artwork/... series posters deduplicate anchored episode/season keys to the series key
            buildThumbUrl(
                "episode-tvdb-81189-1-2",
                "/api/v2/artwork/tvdb/series/81189/poster/w300.rev1.webp?exp=1700000000&sig=rotating",
                serverId = "srv-silo",
            ) shouldBe "/api/v1/media/series-tvdb-81189/thumb?serverId=srv-silo"
            buildThumbUrl(
                "episode-imdb-tt0903747-5-14",
                "/api/v2/item-posters/episode-imdb-tt0903747-5-14?exp=1700&sig=abc",
                serverId = "srv-silo",
            ) shouldBe "/api/v1/media/series-imdb-tt0903747/thumb?serverId=srv-silo"
            // Explicit /still/ paths keep the episode's own key
            buildThumbUrl(
                "episode-tvdb-81189-1-2",
                "/api/v2/artwork/tvdb/episodes/349232/still/w500.rev1.webp?exp=1700&sig=abc",
                serverId = "srv-silo",
            ) shouldBe "/api/v1/media/episode-tvdb-81189-1-2/thumb?serverId=srv-silo"
            // Movies and backdrop requests keep their own key
            buildThumbUrl(
                "movie-tmdb-438631",
                "/api/v2/artwork/tmdb/movies/438631/poster/w300.rev1.webp?exp=1700&sig=abc",
                serverId = "srv-silo",
            ) shouldBe "/api/v1/media/movie-tmdb-438631/thumb?serverId=srv-silo"
            buildArtUrl(
                "episode-tvdb-81189-1-2",
                "/api/v2/artwork/tvdb/series/81189/backdrop/w1920.webp?exp=1700&sig=abc",
            ) shouldBe "/api/v1/media/episode-tvdb-81189-1-2/art"
        }

        test("derives Silo parent series IDs only from well-formed anchored episode and season content IDs") {
            deriveSiloSeriesId("episode-tvdb-296762-1-5") shouldBe "series-tvdb-296762"
            deriveSiloSeriesId("episode-tmdb-1396-0-1") shouldBe "series-tmdb-1396"
            deriveSiloSeriesId("episode-imdb-tt0903747-5-14") shouldBe "series-imdb-tt0903747"
            deriveSiloSeriesId("season-tvdb-296762-1") shouldBe "series-tvdb-296762"
            deriveSiloSeriesId("season-imdb-tt0903747-2") shouldBe "series-imdb-tt0903747"

            deriveSiloSeriesId("movie-tmdb-438631").shouldBeNull()
            deriveSiloSeriesId("series-tvdb-296762").shouldBeNull()
            deriveSiloSeriesId("episode-tvdb-296762-1").shouldBeNull()
            deriveSiloSeriesId("season-tvdb-296762-1-5").shouldBeNull()
            deriveSiloSeriesId("episode-imdb-0903747-1-1").shouldBeNull()
            deriveSiloSeriesId("episode-unknown-123-1-1").shouldBeNull()
            deriveSiloSeriesId("local-0123456789abcdef0123456789ab").shouldBeNull()
            deriveSiloSeriesId("ep-1").shouldBeNull()
        }

        test("falls back to the item's own rating key for other artwork paths and returns null when blank") {
            buildArtUrl("777", "/:/resources/movie-fanart.jpg") shouldBe "/api/v1/media/777/art"
            buildThumbUrl("777", "/:/resources/movie-poster.jpg") shouldBe "/api/v1/media/777/thumb"
            buildArtUrl("777", "  ").shouldBeNull()
            buildArtUrl("777", null).shouldBeNull()
            buildThumbUrl("777", "  ").shouldBeNull()
            buildThumbUrl("777", null).shouldBeNull()
        }
    })

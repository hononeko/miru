package app.hononeko.miru.http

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
